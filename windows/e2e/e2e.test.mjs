// Teste blooddrop.exe contre un faux Drive. Usage : node --test e2e/e2e.test.mjs   (après blood build -o dist/blooddrop.exe)
import { test, before, after, beforeEach } from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { mkdtempSync, readFileSync, writeFileSync, rmSync, readdirSync, existsSync, mkdirSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { randomBytes, randomUUID } from 'node:crypto'
import { startFakeDrive } from './fake_drive.mjs'

const exe = join(import.meta.dirname, '..', 'dist', 'blooddrop.exe')
let drive, home, inbox, seed

function run(args, { onOut } = {}) {
  return new Promise(ok => {
    const p = spawn(exe, args, { env: { ...process.env, BLOODDROP_HOME: home, BLOODDROP_TEST_ENDPOINT: drive.url }, windowsHide: true })
    let out = ''
    p.stdout.on('data', d => { out += d; onOut?.(out) })
    p.stderr.on('data', d => { out += d })
    p.on('close', code => ok({ code, out }))
  })
}
const login = async () => {
  const client = join(home, 'client.json')
  writeFileSync(client, JSON.stringify({ installed: { client_id: 'id', client_secret: 'secret' } }))
  let opened
  const r = await run(['auth', client], { onOut: out => {
    const m = out.match(/(http:\/\/127\.0\.0\.1:\d+\/auth\S+)\s/)
    if (m && !opened) opened = fetch(m[1]).then(x => x.text())
  } })
  return { ...r, page: await opened }
}
const fromPhone = (type, body, { name = 'x.json', id = randomUUID(), props = {}, sha } = {}) => {
  const raw = Buffer.isBuffer(body) ? body : Buffer.from(JSON.stringify({ id, type, content: body, source: 'android', created_at: new Date().toISOString() }))
  const fid = drive.add({ name, mimeType: 'x/y', appProperties: { app: 'blooddrop', v: '1', id, source: 'android', type, consumed: 'false', ...props } }, raw)
  if (sha) drive.files.get(fid).sha = sha
  return fid
}
const drops = () => [...drive.files.values()].filter(f => f.meta.appProperties?.source === 'windows')
const consumed = id => drive.files.get(id).meta.appProperties.consumed

before(async () => {
  drive = await startFakeDrive()
  home = mkdtempSync(join(tmpdir(), 'blooddrop-'))
  const r = await login()
  assert.equal(r.code, 0, r.out)
  assert.match(r.page, /Connexion réussie/)
  seed = readFileSync(join(home, 'session.dpapi'))
})
beforeEach(async () => {
  drive.close(); rmSync(home, { recursive: true, force: true })
  drive = await startFakeDrive()
  home = mkdtempSync(join(tmpdir(), 'blooddrop-'))
  inbox = join(home, 'Reçus é')
  writeFileSync(join(home, 'config.json'), JSON.stringify({ inbox }))
  writeFileSync(join(home, 'session.dpapi'), seed)
})
after(() => { drive.close(); rmSync(home, { recursive: true, force: true }) })

test('la session est chiffrée sur le disque', () => {
  for (const s of ['refresh-1', 'secret', 'client_id']) assert.ok(!seed.includes(s))
})
test('auth refusée si la case Drive est décochée', async () => {
  drive.setScope('openid')
  const r = await login()
  assert.equal(r.code, 1); assert.match(r.out, /cochez la case/)
})
test('texte, accents et lien', async () => {
  assert.match((await run(['send', 'Été', '🩸', '"x"'])).out, /Texte envoyé/)
  assert.match((await run(['send', ' https://example.com/a?b=1 '])).out, /Lien envoyé/)
  const [a, b] = drops().map(f => ({ ...f, json: JSON.parse(f.body) }))
  assert.equal(a.json.content, 'Été 🩸 "x"'); assert.equal(a.meta.appProperties.type, 'text')
  assert.equal(b.json.content, 'https://example.com/a?b=1'); assert.equal(b.meta.appProperties.type, 'url')
  assert.match(b.meta.name, /^\d{8}T\d{6}Z_[0-9a-f]{8}\.json$/)
  assert.deepEqual({ ...b.meta.appProperties, id: '' }, { app: 'blooddrop', v: '1', id: '', source: 'windows', type: 'url', consumed: 'false' })
  assert.equal([...drive.files.values()].filter(f => f.meta.mimeType.endsWith('.folder')).length, 1)
  const h = (await run(['history'])).out
  assert.match(h, /Été 🩸/); assert.match(h, /example\.com/)
})
test('petits fichiers et fichier vide, octets identiques', async () => {
  for (const [name, data] of [['à b.png', randomBytes(300_000)], ['vide.bin', Buffer.alloc(0)]]) {
    writeFileSync(join(home, name), data)
    const r = await run(['send', join(home, name)])
    assert.equal(r.code, 0, r.out)
    assert.ok(drops().find(f => f.meta.name === name).body.equals(data))
  }
})
test('gros fichier par blocs, avec coupures', async () => {
  const data = randomBytes(20_000_001)
  writeFileSync(join(home, 'film.mp4'), data)
  drive.faults.push({ match: /^PUT \/session/, status: 503, reason: 'backendError', times: 1 }, { match: /^PUT \/session/, lose: true, times: 1 })
  const r = await run(['send', join(home, 'film.mp4')])
  assert.equal(r.code, 0, r.out)
  assert.equal(drops().length, 1)
  assert.ok(drops()[0].body.equals(data)); assert.equal(drops()[0].meta.mimeType, 'video/mp4')
  assert.ok(drive.log.filter(l => l.line.startsWith('PUT')).every(l => !l.auth), 'le jeton ne part pas vers l’adresse d’envoi')
})
test('réponse perdue : pas de doublon', async () => {
  await run(['send', 'avant']) // le dossier de cette session existe désormais
  drive.faults.push({ match: /uploadType=multipart/, lose: true, times: 1 })
  assert.equal((await run(['send', 'une fois'])).code, 0)
  assert.equal(drops().length, 2)
})
test('dossier BloodDrop supprimé ou à la corbeille', async () => {
  await run(['send', 'a'])
  const folder = () => [...drive.files].find(([, f]) => f.meta.mimeType.endsWith('.folder') && !f.trashed)
  folder()[1].trashed = true
  assert.equal((await run(['send', 'b'])).code, 0)
  assert.ok(drops().some(f => JSON.parse(f.body).content === 'b' && f.meta.parents[0] === folder()[0]))
  drive.files.delete(folder()[0])
  assert.equal((await run(['send', 'c'])).code, 0)
  assert.ok(drops().some(f => JSON.parse(f.body).content === 'c' && f.meta.parents[0] === folder()[0]))
})
test('refus clairs', async () => {
  assert.match((await run(['send', 'C:\\absent\\x.txt'])).out, /introuvable/)
  mkdirSync(join(home, 'd'))
  assert.match((await run(['send', join(home, 'd')])).out, /est un dossier/)
  drive.faults.push({ match: /upload/, status: 403, reason: 'storageQuotaExceeded', times: 9 })
  assert.match((await run(['send', 'x'])).out, /plein/)
  assert.equal(drops().length, 0)
})
test('jeton expiré : renouvelé. Autorisation révoquée : message', async () => {
  await run(['send', 'a']); drive.expire()
  assert.equal((await run(['send', 'b'])).code, 0)
  drive.revoke()
  const r = await run(['send', 'c'])
  assert.equal(r.code, 1); assert.match(r.out, /blooddrop auth/)
})
test('réception de plusieurs drops, une seule fois', async () => {
  const data = randomBytes(9_000_000)
  const ids = [fromPhone('text', 'salut é'), fromPhone('url', 'https://a.b/c'), fromPhone('file', data, { name: 'IMG 1.jpg' })]
  await new Promise(ok => setTimeout(ok, 5))
  ids.push(fromPhone('file', Buffer.from('2'), { name: 'IMG 1.jpg' }), fromPhone('file', Buffer.alloc(0), { name: 'vide' }))
  const r = await run(['receive'])
  assert.match(r.out, /Reçu : 5/)
  assert.ok(ids.every(id => consumed(id) === 'true'))
  assert.deepEqual(readdirSync(inbox).sort(), ['IMG 1 (2).jpg', 'IMG 1.jpg', 'vide'])
  assert.ok(readFileSync(join(inbox, 'IMG 1.jpg')).equals(data))
  assert.match(readFileSync(join(inbox, 'IMG 1.jpg') + ':Zone.Identifier', 'utf8'), /ZoneId=3/)
  // Arrêt simulé entre l'historique et le marquage.
  drive.files.get(ids[0]).meta.appProperties.consumed = 'false'
  assert.match((await run(['receive'])).out, /Reçu : 0/)
  assert.equal(consumed(ids[0]), 'true')
})
test('drops hostiles ou abîmés', async () => {
  const evil = fromPhone('file', Buffer.from('x'), { name: '..\\..\\évasion.txt' })
  const bad = fromPhone('file', Buffer.from('x'), { name: 'abime.bin', sha: 'ff'.repeat(32) })
  const js = fromPhone('url', 'javascript:alert(1)')
  const other = fromPhone('text', 'x', { props: { id: randomUUID() } })
  const path = fromPhone('text', 'x', { id: '../../x' })
  const v2 = fromPhone('text', 'x', { props: { v: '2' } })
  const good = fromPhone('text', 'bon')
  const r = await run(['receive'])
  assert.match(r.out, /Reçu : 2/)
  assert.deepEqual(readdirSync(inbox), ['.._.._évasion.txt'])
  assert.ok(!existsSync(join(home, 'évasion.txt')))
  assert.equal(consumed(evil), 'true'); assert.equal(consumed(good), 'true')
  for (const id of [bad, js, other, path, v2]) assert.equal(consumed(id), 'false')
})
test('nettoyage : seulement les drops reçus et anciens', async () => {
  const old = '2020-01-01T00:00:00.000Z'
  const a = fromPhone('text', 'a', { props: { consumed: 'true' } }), b = fromPhone('text', 'b'), c = fromPhone('text', 'c', { props: { consumed: 'true' } })
  drive.files.get(a).createdTime = old; drive.files.get(b).createdTime = old
  assert.match((await run(['clean', '30'])).out, /^1 /)
  assert.deepEqual([a, b, c].map(id => drive.files.get(id).trashed), [true, false, false])
})
test('actions de notification : entrées invalides', async () => {
  for (const u of ['', 'blooddrop://open/' + randomUUID(), 'blooddrop://open/..%5c..', 'file:///c:/windows']) assert.notEqual((await run(['handle', u])).code, 0)
})
test('le journal ne contient ni jeton ni contenu', async () => {
  fromPhone('file', Buffer.from('x'), { name: 'secret-nom.bin', sha: 'ff'.repeat(32) })
  await run(['receive'])
  const log = readFileSync(join(home, 'log.txt'), 'utf8')
  assert.match(log, /abîmé/); assert.ok(!/tok-|refresh|secret-nom/.test(log))
})
test('daemon : réception, connexion perdue puis rétablie, arrêt propre', async t => {
  const p = spawn(exe.replace('.exe', 'w.exe'), ['daemon'], { env: { ...process.env, BLOODDROP_HOME: home, BLOODDROP_TEST_ENDPOINT: drive.url }, stdio: 'ignore' })
  const ended = new Promise(ok => p.on('close', ok))
  t.after(() => p.kill())
  const until = async (what, f, s = 20) => {
    for (const end = Date.now() + s * 1000; Date.now() < end; await new Promise(ok => setTimeout(ok, 200))) if (f()) return
    assert.fail('délai dépassé : ' + what + '\n' + readFileSync(join(home, 'log.txt'), 'utf8'))
  }
  const log = () => (existsSync(join(home, 'log.txt')) ? readFileSync(join(home, 'log.txt'), 'utf8') : '')
  await until('démarrage', () => p.exitCode !== null || log().includes('démarrage'))
  if (p.exitCode === 0) return t.skip('un autre daemon Blood Drop tourne déjà')
  const a = fromPhone('text', 'Test de Blood Drop')
  await until('premier drop', () => consumed(a) === 'true')
  assert.match((await run(['daemon'])).out, /tourne déjà/)
  drive.revoke()
  await until('déconnexion', () => log().includes('SignedOut'))
  drive.restore()
  const b = fromPhone('url', 'https://example.com/')
  await until('reprise', () => consumed(b) === 'true', 70)
  const tray = what => new Promise(ok => spawn('powershell', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', join(import.meta.dirname, 'tray.ps1'), String(p.pid), what]).on('close', ok))
  assert.equal((await run(['history'])).out.match(/•/g)?.length, 2)
  assert.equal(await tray('menu'), 0)
  await new Promise(ok => setTimeout(ok, 1000))
  assert.doesNotMatch((await run(['history'])).out, /•/, 'ouvrir le menu marque tout comme lu')
  // Clic gauche : la fenêtre s'ouvre, dans un autre processus.
  fromPhone('text', 'Vu dans la fenêtre')
  await until('réception', () => [...drive.files.values()].every(f => f.meta.appProperties?.consumed !== 'false'))
  assert.equal(await tray('open'), 0)
  const child = await new Promise(ok => {
    const q = spawn('powershell', ['-NoProfile', '-Command', `Start-Sleep 1; (Get-CimInstance Win32_Process -Filter "ParentProcessId=${p.pid} and Name='blooddropw.exe'").ProcessId`])
    let out = ''
    q.stdout.on('data', d => { out += d })
    q.on('close', () => ok(Number(out)))
  })
  assert.ok(child, 'fenêtre lancée')
  if (process.env.BLOODDROP_SHOTS) await ps('window.ps1', child, 'shot', join(process.env.BLOODDROP_SHOTS, 'tray.png'))
  assert.doesNotMatch((await run(['history'])).out, /•/)
  await ps('window.ps1', child, 'key', 0x1B)
  assert.equal(await tray('quit'), 0)
  assert.equal(await ended, 0)
  assert.match(log(), /arrêt/)
})

const ps = (file, ...args) => new Promise(ok => spawn('powershell', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', join(import.meta.dirname, file), ...args.map(String)]).on('close', ok))
const history = async () => (await run(['history'])).out
// Ouvre une vraie fenêtre quelques secondes. BLOODDROP_SHOTS=dossier garde des captures.
test('fenêtre : affichage, envoi, suppressions', async t => {
  const env = { ...process.env, BLOODDROP_HOME: home, BLOODDROP_TEST_ENDPOINT: drive.url }
  const first = fromPhone('url', 'https://example.com/une/adresse/plutot/longue/pour/voir/comment/elle/passe/a/la/ligne?x=1')
  fromPhone('file', randomBytes(2000), { name: 'Photo de vacances.jpg' })
  await run(['receive'])
  await run(['send', 'Un texte envoyé depuis le PC'])
  const last = fromPhone('text', 'Bonjour 🩸 du téléphone\nsur deux lignes')
  await run(['receive'])
  assert.equal((await history()).match(/•/g)?.length, 3)
  const daemon = spawn(exe.replace('.exe', 'w.exe'), ['daemon'], { env, stdio: 'ignore' })
  const p = spawn(exe.replace('.exe', 'w.exe'), ['window'], { env, stdio: 'ignore' })
  const ended = new Promise(ok => p.on('close', ok))
  t.after(() => { p.kill(); daemon.kill() })
  const until = async (what, f) => {
    for (const end = Date.now() + 25_000; Date.now() < end; await new Promise(ok => setTimeout(ok, 200))) if (await f()) return
    assert.fail('délai dépassé : ' + what)
  }
  const sent = text => drops().filter(f => f.meta.mimeType === 'application/json' && JSON.parse(f.body).content === text).length
  const win = async (...a) => { assert.equal(await ps('window.ps1', p.pid, ...a), 0, a.join(' ')); await new Promise(ok => setTimeout(ok, 900)) }
  const shot = async name => { if (process.env.BLOODDROP_SHOTS) await win('shot', join(process.env.BLOODDROP_SHOTS, name + '.png')) }
  // Un brouillon empêche la fermeture automatique quand le test perd le premier plan.
  await win('type', 'Écrit dans la fenêtre')
  assert.doesNotMatch(await history(), /•/, 'ouvrir la fenêtre marque tout comme lu')
  await shot('liste')
  await win('drag', 150, 100, 260)
  await shot('glisse')
  assert.match(await history(), /Bonjour/, 'glisser ne supprime pas')
  await win('click', 30, 100)
  assert.doesNotMatch(await history(), /Bonjour/)
  drive.files.get(last).meta.appProperties.consumed = 'false'
  await until('drop marqué de nouveau', () => consumed(last) === 'true')
  assert.doesNotMatch(await history(), /Bonjour/, 'un élément supprimé ne revient pas')
  await win('drag', 150, 100, 170)
  await win('click', 30, 100)
  assert.match(await history(), /envoyé depuis le PC/, 'un petit glissement ne découvre pas la poubelle')
  await win('click', 305, 34)
  await shot('question')
  await win('key', 0x1B)
  assert.match(await history(), /example\.com/, 'annuler garde tout')
  await win('click', 305, 34)
  await win('click', 280, 340)
  assert.match(await history(), /Aucun élément/)
  assert.ok(existsSync(join(inbox, 'Photo de vacances.jpg')), 'les fichiers reçus restent')
  assert.equal(consumed(first), 'true')
  await shot('vide')
  // Affiché tout de suite, envoyé dès que Drive répond, une seule fois.
  drive.faults.push({ match: /upload/, status: 503, times: 2 })
  await win('click', 350, 545, 'brouillon')
  assert.match(await history(), /en attente  Écrit dans la fenêtre/)
  assert.equal(sent('Écrit dans la fenêtre'), 0)
  await shot('attente')
  await until('envoi', () => sent('Écrit dans la fenêtre') === 1)
  // Lien collé sur deux lignes, puis Drive plein, puis nouvel essai en cliquant.
  const link = 'https://github.com/utilisateur-exemple/blood-drop'
  await win('paste', link)
  await shot('lien')
  drive.faults.push({ match: /upload/, status: 403, reason: 'storageQuotaExceeded', times: 1 })
  await win('click', 350, 545, 'brouillon')
  await new Promise(ok => setTimeout(ok, 1500))
  assert.equal(sent(link), 0)
  await shot('echec')
  await win('click', 150, 100)
  await until('nouvel essai', () => sent(link) === 1)
  await win('type', 'fin')
  await shot('envoye')
  await win('type', 'x')
  await win('key', 0x1B)
  assert.equal(await ended, 0)
})

test('reconnexion sans le fichier client', async () => {
  let opened
  const r = await run(['auth'], { onOut: out => {
    const m = out.match(/(http:\/\/127\.0\.0\.1:\d+\/auth\S+)\s/)
    if (m && !opened) opened = fetch(m[1])
  } })
  assert.equal(r.code, 0, r.out)
})
test('version sans console, comme depuis le clic droit', async () => {
  const path = join(home, 'clic droit é.txt')
  writeFileSync(path, 'x')
  const p = spawn(exe.replace('.exe', 'w.exe'), ['send', '--notify', path], { env: { ...process.env, BLOODDROP_HOME: home, BLOODDROP_TEST_ENDPOINT: drive.url }, stdio: 'ignore' })
  assert.equal(await new Promise(ok => p.on('close', ok)), 0)
  assert.equal(drops()[0].meta.name, 'clic droit é.txt')
})
// Remplace un instant le presse-papiers, puis le restaure : à demander avec BLOODDROP_TEST_CLIPBOARD=1.
test('presse-papiers', { skip: !process.env.BLOODDROP_TEST_CLIPBOARD }, async t => {
  const ps = (script, env = {}) => new Promise(ok => {
    const p = spawn('powershell', ['-NoProfile', '-Sta', '-Command', '[Console]::OutputEncoding=[Text.Encoding]::UTF8;' + script], { env: { ...process.env, ...env } })
    let out = ''
    p.stdout.setEncoding('utf8').on('data', d => { out += d })
    p.on('close', () => ok(out.replace(/\r?\n$/, '')))
  })
  const forms = 'Add-Type -AssemblyName System.Windows.Forms;$c=[Windows.Forms.Clipboard];'
  const state = await ps(forms + 'if($c::ContainsText()){"text"+[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($c::GetText()))}elseif($c::GetDataObject().GetFormats().Count -eq 0){"empty"}else{"other"}')
  if (state === 'other' || state.length > 30000) return t.skip('le presse-papiers contient autre chose que du texte')
  try {
    const id = randomUUID()
    fromPhone('text', 'Reçu é 🩸\nligne 2', { id })
    await run(['receive'])
    assert.equal((await run(['handle', 'blooddrop://copy/' + id])).code, 0)
    assert.equal(await ps(forms + '$c::GetText()'), 'Reçu é 🩸\nligne 2')
    assert.match((await run(['send', '--clipboard'])).out, /Texte envoyé/)
    assert.equal(JSON.parse(drops()[0].body).content, 'Reçu é 🩸\nligne 2')
    const files = ['un é.bin', 'deux.bin'].map(n => join(home, n))
    files.forEach(f => writeFileSync(f, 'x'))
    await ps(forms + '$l=New-Object Collections.Specialized.StringCollection;$env:BD_FILES -split "\\|"|%{[void]$l.Add($_)};$c::SetFileDropList($l)', { BD_FILES: files.join('|') })
    assert.match((await run(['send', '--clipboard'])).out, /2 fichiers envoyés/)
  } finally {
    await ps(forms + (state === 'empty' ? '$c::Clear()' : '$c::SetText([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($env:BD_OLD)))'), { BD_OLD: state.slice(4) })
  }
})
