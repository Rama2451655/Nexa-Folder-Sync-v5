package com.triovision.foldersync

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Keeps sign-in tokens encrypted on the device (Android Keystore). */
class TokenStore(context: Context) {

    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "secure_auth",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var accessToken: String?
        get() = prefs.getString("at", null)
        set(v) { prefs.edit().putString("at", v).apply() }

    var refreshToken: String?
        get() = prefs.getString("rt", null)
        set(v) { prefs.edit().putString("rt", v).apply() }

    var expiresAt: Long
        get() = prefs.getLong("exp", 0L)
        set(v) { prefs.edit().putLong("exp", v).apply() }

    var userName: String?
        get() = prefs.getString("user", null)
        set(v) { prefs.edit().putString("user", v).apply() }

    var pkceVerifier: String?
        get() = prefs.getString("pv", null)
        set(v) { prefs.edit().putString("pv", v).apply() }

    var pkceState: String?
        get() = prefs.getString("ps", null)
        set(v) { prefs.edit().putString("ps", v).apply() }

    fun clearAll() { prefs.edit().clear().apply() }
}
