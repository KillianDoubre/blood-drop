// Faux Google Drive en mémoire, sur 127.0.0.1. Couvre ce que Blood Drop utilise, avec pannes à la demande.
import { createServer } from 'node:http'
import { createHash, randomUUID } from 'node:crypto'
import { fileURLToPath } from 'node:url'

export async function startFakeDrive({ port = 0, control = false } = {}) {
  const files = new Map() // id -> { meta, body, createdTime, trashed }
  const uploads = new Map()
  const log = []
  const tokens = new Set()
  if (control) for (const t of ['test', 'test2']) tokens.add(t)
  const faults = [] // { match, status, reason, drop, lose, times }
  let refreshOk = true
  let scope = 'https://www.googleapis.com/auth/drive.file'

  const add = (meta, body) => {
    const id = 'F' + randomUUID().slice(0, 8)
    files.set(id, { meta, body, createdTime: new Date().toISOString(), trashed: false })
    return id
  }
  const parentTrashed = f => (f.meta.parents ?? []).some(p => files.get(p)?.trashed)
  const view = ([id, f]) => ({
    id, name: f.meta.name, mimeType: f.meta.mimeType, size: String(f.body.length), createdTime: f.createdTime,
    sha256Checksum: f.sha ?? createHash('sha256').update(f.body).digest('hex'), appProperties: f.meta.appProperties, trashed: f.trashed || parentTrashed(f),
  })
  // Comprend uniquement les conditions reliées par « and » qu'émet Blood Drop.
  const matches = (v, q) => q.split(/ and (?!value=)/).every(c => {
    let m
    if (c === 'trashed=false') return !v.trashed
    if ((m = c.match(/^mimeType(!?)='(.*)'$/))) return (v.mimeType === m[2]) !== !!m[1]
    if ((m = c.match(/^createdTime<'(.*)'$/))) return v.createdTime < m[1]
    if ((m = c.match(/^appProperties has \{ key='(.*)' and value='(.*)' \}$/))) return v.appProperties?.[m[1]] === m[2]
    throw new Error('condition inconnue : ' + c)
  })
  const server = createServer(async (req, res) => {
    const chunks = []
    for await (const c of req) chunks.push(c)
    const body = Buffer.concat(chunks)
    const url = new URL(req.url, 'http://x')
    const line = req.method + ' ' + url.pathname + url.search
    log.push({ line, auth: req.headers.authorization, range: req.headers['content-range'], size: body.length })
    const json = (status, o, h = {}) => { res.writeHead(status, { 'content-type': 'application/json', ...h }); res.end(JSON.stringify(o)) }
    const error = (status, reason) => json(status, { error: { code: status, errors: [{ reason }] } })
    if (control && url.pathname.startsWith('/test/')) {
      const p = url.searchParams
      const match = new RegExp(p.get('match') ?? '^$')
      const run = {
        lose: () => faults.push({ match, lose: true, times: 1 }),
        fail: () => faults.push({ match, status: Number(p.get('status')), reason: p.get('reason'), times: 99 }),
        refuse: () => tokens.delete(p.get('token')),
        'trash-folder': () => { for (const f of files.values()) if (f.meta.mimeType.endsWith('.folder')) f.trashed = true },
        list: () => 0,
      }[url.pathname.slice(6)]
      if (!run) return error(404, 'notFound')
      run()
      return json(200, [...files].map(view))
    }
    let lose = false
    const fault = faults.find(f => f.times > 0 && f.match.test(line))
    if (fault) {
      fault.times--
      if (fault.lose) lose = true // traite la requête puis coupe avant de répondre
      else if (fault.drop) return req.socket.destroy()
      else return error(fault.status, fault.reason)
    }
    const send = (status, o, h) => (lose ? req.socket.destroy() : json(status, o, h))

    if (url.pathname === '/auth') {
      const back = url.searchParams.get('redirect_uri') + '?state=' + url.searchParams.get('state') + '&code=4%2Fcode-' + url.searchParams.get('code_challenge')
      res.writeHead(302, { location: back }); return res.end()
    }
    if (url.pathname === '/token') {
      const form = new URLSearchParams(body.toString())
      if (form.get('grant_type') === 'authorization_code') {
        const want = createHash('sha256').update(form.get('code_verifier')).digest('base64url')
        if (form.get('code') !== '4/code-' + want) return json(400, { error: 'invalid_grant' })
      } else if (!refreshOk || form.get('refresh_token') !== 'refresh-1') return json(400, { error: 'invalid_grant' })
      const t = 'tok-' + randomUUID()
      tokens.add(t)
      return json(200, { access_token: t, expires_in: 3599, scope, token_type: 'Bearer', ...(form.get('code') ? { refresh_token: 'refresh-1' } : {}) })
    }
    if (url.pathname.startsWith('/session/')) {
      const u = uploads.get(url.pathname.slice(9))
      if (!u) return error(404, 'notFound')
      const m = req.headers['content-range'].match(/^bytes (?:(\d+)-(\d+)|\*)\/(\d+)$/)
      if (m[1] !== undefined) {
        if (Number(m[1]) !== u.got.length || Number(m[2]) - Number(m[1]) + 1 !== body.length) return error(400, 'badRange')
        u.got = Buffer.concat([u.got, body])
      }
      if (u.got.length === Number(m[3])) return send(200, view([(u.id ??= add(u.meta, u.got)), files.get(u.id)]))
      return send(308, {}, u.got.length ? { range: 'bytes=0-' + (u.got.length - 1) } : {})
    }
    if (!tokens.has((req.headers.authorization ?? '').replace('Bearer ', ''))) return error(401, 'authError')
    if (url.pathname === '/upload/drive/v3/files' && url.searchParams.get('uploadType') === 'resumable') {
      const meta = JSON.parse(body)
      if (meta.parents && !files.has(meta.parents[0])) return error(404, 'notFound')
      const id = randomUUID()
      uploads.set(id, { meta, got: Buffer.alloc(0) })
      res.writeHead(200, { location: 'http://' + req.headers.host + '/session/' + id }); return res.end()
    }
    if (url.pathname === '/upload/drive/v3/files') {
      const b = req.headers['content-type'].match(/boundary=(.+)$/)[1]
      const start = body.indexOf('\r\n\r\n') + 4
      const metaEnd = body.indexOf('\r\n--' + b, start)
      const dataStart = body.indexOf('\r\n\r\n', metaEnd) + 4
      const meta = JSON.parse(body.subarray(start, metaEnd))
      if (meta.parents && !files.has(meta.parents[0])) return error(404, 'notFound')
      const id = add(meta, Buffer.from(body.subarray(dataStart, body.lastIndexOf('\r\n--' + b + '--'))))
      return send(200, view([id, files.get(id)]))
    }
    if (url.pathname === '/drive/v3/files' && req.method === 'GET') {
      const all = [...files].map(view).filter(v => matches(v, url.searchParams.get('q'))).sort((a, b) => (a.createdTime < b.createdTime ? -1 : 1))
      const at = Number(url.searchParams.get('pageToken') ?? 0), size = 2 // petites pages : la pagination est toujours exercée
      return send(200, { files: all.slice(at, at + size), ...(at + size < all.length ? { nextPageToken: String(at + size) } : {}) })
    }
    if (url.pathname === '/drive/v3/files') { const id = add(JSON.parse(body), Buffer.alloc(0)); return send(200, { id }) }
    const id = url.pathname.replace('/drive/v3/files/', ''), f = files.get(id)
    if (!f) return error(404, 'notFound')
    if (req.method === 'PATCH') {
      const p = JSON.parse(body)
      Object.assign((f.meta.appProperties ??= {}), p.appProperties)
      if (p.trashed) f.trashed = true
      return send(200, { id })
    }
    const r = (req.headers.range ?? '').match(/^bytes=(\d+)-(\d+)$/)
    const part = r ? f.body.subarray(Number(r[1]), Number(r[2]) + 1) : f.body
    res.writeHead(r ? 206 : 200); res.end(part)
  })
  await new Promise(ok => server.listen(port, '127.0.0.1', ok))
  return {
    url: 'http://127.0.0.1:' + server.address().port, files, log, faults, uploads, add,
    revoke: () => { refreshOk = false; tokens.clear() }, restore: () => { refreshOk = true },
    expire: () => tokens.clear(), setScope: s => { scope = s }, close: () => { server.closeAllConnections(); server.close() },
  }
}

// Seul : node e2e/fake_drive.mjs [port]. Affiche son adresse, accepte les jetons « test » et « test2 » et les commandes /test/….
if (process.argv[1] === fileURLToPath(import.meta.url)) console.log((await startFakeDrive({ port: Number(process.argv[2] ?? 0), control: true })).url)
