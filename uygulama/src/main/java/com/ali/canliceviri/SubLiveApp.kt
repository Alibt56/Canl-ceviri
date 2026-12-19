package com.ali.canliceviri

import android.app.Application
import java.io.File

class SubLiveApp : Application() {

    private lateinit var permanentCacheDir: File

    override fun onCreate() {
        super.onCreate()
        permanentCacheDir = File(filesDir, "kalici_dil_modelleri")
        if (!permanentCacheDir.exists()) {
            permanentCacheDir.mkdirs()
        }
        migrateOldCacheOnce()
    }

    // ML Kit ve tüm kütüphanelerin cacheDir() çağrılarını otomatik olarak filesDir (Kullanıcı bilgisi) içine yönlendirir
    override fun getCacheDir(): File {
        val dir = File(filesDir, "kalici_dil_modelleri")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    override fun getCodeCacheDir(): File {
        val dir = File(filesDir, "kalici_code_cache")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private fun migrateOldCacheOnce() {
        try {
            val realSystemCache = super.getCacheDir()
            realSystemCache.listFiles()?.forEach { child ->
                val target = File(permanentCacheDir, child.name)
                if (!target.exists()) {
                    child.copyRecursively(target, overwrite = true)
                }
                child.deleteRecursively()
            }
        } catch (_: Exception) {}
    }
}
