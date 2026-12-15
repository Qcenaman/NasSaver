package com.qcenaman.nassaver.service

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.qcenaman.nassaver.core.share.FolderLogins
import com.qcenaman.nassaver.core.share.Shares
import com.qcenaman.nassaver.core.share.Spaces
import java.io.File

/**
 * Share links from the ADB shell, without the login; every other caller is refused.
 *
 *     content call --uri content://com.qcenaman.nassaver.shares --method create --arg /storage/emulated/0/a.zip [--extra days:i:7]
 *     content call --uri content://com.qcenaman.nassaver.shares --method list
 *     content call --uri content://com.qcenaman.nassaver.shares --method delete --arg <token>
 *     content call --uri content://com.qcenaman.nassaver.shares --method drives
 *     content call --uri content://com.qcenaman.nassaver.shares --method public
 *
 * Private folders (a link that opens one folder; limit 100 to 5120 MB, 5120 by default):
 *
 *     content call --uri content://com.qcenaman.nassaver.shares --method folder --arg /storage/X/Shared/ana [--extra name:s:Ana] [--extra mb:i:5120]
 *     content call --uri content://com.qcenaman.nassaver.shares --method folders
 *     content call --uri content://com.qcenaman.nassaver.shares --method folder_delete --arg <token>
 *     content call --uri content://com.qcenaman.nassaver.shares --method log [--arg <lines>]
 *     content call --uri content://com.qcenaman.nassaver.shares --method tablet [--arg <CodeRoom address>]
 *     content call --uri content://com.qcenaman.nassaver.shares --method laptop [--arg <QwenRoom address>]
 */
class ShareProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uid = Binder.getCallingUid()
        if (uid != Process.SHELL_UID && uid != Process.ROOT_UID) throw SecurityException("only the ADB shell may manage share links")
        val ctx = context ?: throw IllegalStateException("no context")
        val shares = ShareLinks.get(ctx)
        val out = Bundle()
        when (method) {
            "create" -> {
                val days = extras?.getInt("days", 0) ?: 0
                val path = arg.orEmpty()
                // A path as the web page shows it ("/TV storage/a.zip"), or the real one ("/storage/emulated/0/a.zip").
                val share = if (days !in 0..Shares.MAX_DAYS) null else shares.create(path, days) ?: shares.createForFile(File(path), days)
                    ?: shares.createFolder(path, days) ?: shares.createForFolder(File(path), days)
                if (share == null) {
                    out.putString("error", "only a file or folder on a shared drive can get a link; days is 0 (for ever) to ${Shares.MAX_DAYS}")
                } else {
                    out.putString("url", Shares.urlOf(share))
                    // The address to hand out; empty while the public address is not up.
                    out.putString("link", PublicTunnel.url()?.let { it + Shares.urlOf(share) }.orEmpty())
                    out.putString("token", share.token)
                    out.putLong("expires", share.expires)
                }
            }
            "list" -> shares.list().forEachIndexed { i, s ->
                val kind = if (s.kind == Shares.Kind.FILE) "" else "kind=${s.kind.name.lowercase()} items=${shares.itemsOf(s).size} "
                val target = if (s.kind == Shares.Kind.LIST) s.title else s.file
                out.putString("link$i", "${Shares.urlOf(s)} ${kind}downloads=${s.downloads} plays=${s.plays} expires=${s.expires} file=$target")
            }
            "delete" -> out.putBoolean("deleted", shares.delete(arg.orEmpty()))
            "folder" -> {
                val spaces = ShareLinks.spaces(ctx)
                val dir = File(arg.orEmpty())
                val mb = extras?.getInt("mb", 0)?.takeIf { it > 0 }?.toLong() ?: (Spaces.DEFAULT_QUOTA / Spaces.MB)
                val space = spaces.create(extras?.getString("name").orEmpty().ifEmpty { dir.name }, dir, mb * Spaces.MB)
                if (space == null) {
                    out.putString("error", "the folder must be inside a shared drive (not the drive itself)")
                } else {
                    out.putString("url", Spaces.urlOf(space))
                    out.putString("link", PublicTunnel.url()?.let { it + Spaces.urlOf(space) }.orEmpty())
                    out.putString("token", space.token)
                    out.putString("dir", space.dir)
                    out.putLong("quota", space.quota)
                    out.putLong("used", spaces.used(space))
                }
            }
            "folders" -> ShareLinks.spaces(ctx).let { spaces ->
                spaces.list().forEachIndexed { i, s ->
                    out.putString("folder$i", "${Spaces.urlOf(s)} used=${spaces.used(s)} quota=${s.quota} name=${s.name} dir=${s.dir}")
                }
            }
            "folder_delete" -> out.putBoolean("deleted", ShareLinks.spaces(ctx).delete(arg.orEmpty()))
            "log" -> out.putString("log", Logs.get(ctx).tail(arg?.toIntOrNull()?.coerceIn(1, 300) ?: 40).joinToString("\n"))
            "drives" -> ShareLinks.fs(ctx).drives().forEachIndexed { i, d ->
                out.putString("drive$i", "${d.name} = ${d.root.path} (free ${d.root.usableSpace / (1024 * 1024)} MB)")
            }
            "public" -> PublicTunnel.state.let {
                out.putString("status", it.status); out.putString("url", it.url); out.putString("login", it.login); out.putString("error", it.error)
            }
            "tablet" -> tablet(ctx, arg, out, FolderLogins.Source.TABLET)
            "laptop" -> tablet(ctx, arg, out, FolderLogins.Source.LAPTOP)
            else -> out.putString(
                "error",
                "methods: create <file path> [days], list, delete <token>, drives, public, folder <dir> [name] [mb], folders, " +
                    "folder_delete <token>, tablet [CodeRoom address], laptop [QwenRoom address]",
            )
        }
        return out
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    /** Folder logins: with [arg], where CodeRoom's API is; either way the logins are fetched and the state reported. */
    /** Shows or sets where one device's folders API is ([source]), with the key that device must use. */
    private fun tablet(ctx: Context, arg: String?, out: Bundle, source: FolderLogins.Source) {
        val logins = ShareLinks.logins(ctx)
        val st = if (arg.isNullOrBlank()) logins.status(source) else logins.setUrl(arg, source)
        if (st == null) {
            out.putString("error", "the address must be like https://host or http://host:port, nothing after it")
            return
        }
        out.putString("url", st.url)
        out.putString("key", st.key)
        out.putInt("users", st.users)
        out.putLong("synced", st.synced)
        out.putString("error", st.error)
    }
}
