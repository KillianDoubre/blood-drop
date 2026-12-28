package com.blooddrop.android

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class App : Application(), Memory, Configuration.Provider {
    val store by lazy { Store(this) }
    val io = Executors.newCachedThreadPool()!!
    private val prefs by lazy { getSharedPreferences("drive", Context.MODE_PRIVATE) }

    /** Vrai tant que l'écran principal est affiché : pas de notification de réception. */
    @Volatile var onScreen = false

    override var folderId: String
        get() = prefs.getString("folder", "")!!
        set(v) = prefs.edit().putString("folder", v).apply()

    val drive by lazy {
        if (BuildConfig.TEST_ENDPOINT.isNotEmpty()) Drive(BuildConfig.TEST_ENDPOINT, this) { "test" }
        else Drive(Drive.GOOGLE, this, ::token)
    }

    override val workManagerConfiguration get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        Notices.createChannels(this)
        Work.schedule(this)
    }

    // Les services Google Play gardent l'autorisation et renouvellent les jetons : rien n'est stocké ici.
    private val client by lazy { Identity.getAuthorizationClient(this) }

    fun authorize(): Task<AuthorizationResult> =
        client.authorize(AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(DRIVE_FILE))).build())

    private fun token(refused: String?): String {
        if (refused != null) await(client.clearToken(ClearTokenRequest.builder().setToken(refused).build()))
        val r = await(authorize())
        if (r.hasResolution()) throw Drive.signIn()
        return r.accessToken ?: throw Drive.signIn()
    }

    private fun <T> await(task: Task<T>): T = try {
        Tasks.await(task, 30, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
        val code = (e.cause as? ApiException)?.statusCode
        if (code == CommonStatusCodes.NETWORK_ERROR || code == CommonStatusCodes.TIMEOUT || code == CommonStatusCodes.INTERNAL_ERROR) {
            throw IOException("Services Google injoignables ($code)", e)
        }
        throw DriveError(DriveError.Why.SIGN_IN, "Connexion à Google refusée (code $code).")
    } catch (e: TimeoutException) {
        throw IOException("Services Google injoignables", e)
    }

    companion object {
        private const val DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
    }
}

val Context.app get() = applicationContext as App
