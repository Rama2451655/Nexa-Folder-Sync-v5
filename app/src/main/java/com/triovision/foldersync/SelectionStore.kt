package com.triovision.foldersync

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * One ticked folder. [key] is the chain of document ids from the picked location down to this
 * folder (prefixed by the location), so we can tell whether one selection sits inside another.
 */
data class Sel(val tree: String, val docId: String, val name: String, val key: String)

object SelectionStore {

    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load(c: Context): MutableList<Sel> {
        val granted = c.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri.toString() }
            .toSet()
        val out = mutableListOf<Sel>()
        try {
            val arr = JSONArray(prefs(c).getString("sel", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val s = Sel(o.getString("t"), o.getString("d"), o.getString("n"), o.getString("k"))
                if (s.tree == "file" || s.tree in granted) out.add(s)
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun save(c: Context, list: List<Sel>) {
        val arr = JSONArray()
        for (s in list) {
            arr.put(JSONObject().put("t", s.tree).put("d", s.docId).put("n", s.name).put("k", s.key))
        }
        prefs(c).edit().putString("sel", arr.toString()).apply()
    }

    /** Drop folders that sit inside another selected folder (they would be uploaded twice). */
    fun prune(list: List<Sel>): List<Sel> =
        list.filter { s -> list.none { o -> o !== s && (s.key.startsWith(o.key + "\n") || s.key.startsWith(o.key + "/")) } }

    fun lastRoot(c: Context): Uri? {
        val s = prefs(c).getString("lastRoot", null) ?: return null
        val uri = Uri.parse(s)
        val ok = c.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        return if (ok) uri else null
    }

    fun setLastRoot(c: Context, uri: Uri) {
        prefs(c).edit().putString("lastRoot", uri.toString()).apply()
    }
}
