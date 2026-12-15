package com.qcenaman.nassaver.core.share

import com.qcenaman.nassaver.core.fs.Mime
import com.qcenaman.nassaver.core.http.Http
import com.qcenaman.nassaver.core.http.Response
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The page of a private folder: its subfolders, then its files newest first, with upload, download and delete. */
object FolderPage {
    class Entry(val name: String, val size: Long, val modified: Long, val dir: Boolean = false)

    /**
     * [title] is HTML already. [top] (HTML, which may hold a form posting to the page itself) goes above the upload button.
     * The page's links and uploads are relative, so it works under any folder address that ends in "/". [up] adds a
     * link to the folder above.
     */
    fun render(title: String, used: Long, quota: Long, entries: List<Entry>, top: String = "", up: Boolean = false): Response {
        val pct = if (quota > 0) (used * 100 / quota).coerceIn(0, 100) else 100
        val day = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        val folders = entries.filter { it.dir }.sortedBy { it.name.lowercase(Locale.ROOT) }.joinToString("") { d ->
            val u = Http.encodePath(d.name) + "/"
            "<li><span class=\"ic\">📁</span><div class=\"n\"><a href=\"$u\">${esc(d.name)}</a>" +
                "<small>${if (d.modified > 0) day.format(Date(d.modified)) else "folder"}</small></div></li>"
        }
        val back = if (up) "<li><span class=\"ic\">⬆</span><div class=\"n\"><a href=\"../\">Up one folder</a></div></li>" else ""
        val rows = back + folders + entries.filter { !it.dir }.sortedByDescending { it.modified }.joinToString("") { f ->
            val u = Http.encodePath(f.name)
            val type = Mime.of(f.name)
            val thumb = when {
                type.startsWith("image/") -> "<img src=\"$u?view\" alt=\"\" loading=\"lazy\">"
                type.startsWith("video/") -> "<span class=\"ic\">🎬</span>"
                else -> "<span class=\"ic\">📄</span>"
            }
            "<li>$thumb<div class=\"n\"><a href=\"$u?view\" target=\"_blank\" rel=\"noreferrer\">${esc(f.name)}</a>" +
                "<small>${Spaces.size(f.size)} · ${day.format(Date(f.modified))}</small></div>" +
                "<a class=\"b\" href=\"$u\" title=\"Download\">⬇</a>" +
                "<button class=\"b\" data-n=\"${esc(f.name)}\" title=\"Delete\">✕</button></li>"
        }
        val html = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer"><title>$title</title><style>
:root{color-scheme:light dark;--bg:#f6f7f9;--card:#fff;--fg:#111827;--muted:#6b7280;--line:#e5e7eb;--accent:#2563eb;--bad:#dc2626}
@media (prefers-color-scheme:dark){:root{--bg:#0f1115;--card:#181b21;--fg:#e5e7eb;--muted:#9ca3af;--line:#2a2f37;--accent:#60a5fa;--bad:#f87171}}
body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.5 system-ui,sans-serif}main{max-width:720px;margin:0 auto;padding:24px 16px}
h1{font-size:22px;margin:0 0 4px}.m{color:var(--muted);margin:0 0 8px}.bar{height:8px;background:var(--line);border-radius:4px;overflow:hidden;margin:0 0 18px}
.bar i{display:block;height:100%;background:var(--accent)}.full .bar i{background:var(--bad)}
.up{display:block;padding:12px;border-radius:10px;background:var(--accent);color:#fff;font-weight:600;text-align:center;cursor:pointer}.up input{display:none}
ul{list-style:none;padding:0;margin:16px 0 0}li{display:flex;align-items:center;gap:12px;background:var(--card);border:1px solid var(--line);border-radius:10px;padding:8px;margin:0 0 8px}
li img,.ic{width:56px;height:56px;border-radius:6px;object-fit:cover;flex:none;display:flex;align-items:center;justify-content:center;font-size:28px;background:var(--line)}
.n{flex:1;min-width:0}.n a{color:inherit;display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.n small{color:var(--muted)}
.b{flex:none;width:40px;height:40px;border:1px solid var(--line);border-radius:8px;background:transparent;color:inherit;font-size:18px;display:flex;align-items:center;justify-content:center;text-decoration:none;cursor:pointer}
</style></head><body><main class="${if (pct >= 100) "full" else ""}"><h1>$title</h1>
<p class="m">${Spaces.size(used)} of ${Spaces.size(quota)} used</p><div class="bar"><i style="width:$pct%"></i></div>
$top<label class="up">Upload files<input id="f" type="file" multiple></label><p id="st" class="m"></p>
${if (rows.isEmpty()) "<p class=\"m\">No files yet.</p>" else "<ul>$rows</ul>"}
</main><script>
const st=document.getElementById('st');
document.getElementById('f').onchange=async e=>{
 let ok=true;
 for(const file of e.target.files){
  ok=await new Promise(done=>{const x=new XMLHttpRequest();x.open('PUT',encodeURIComponent(file.name));
   x.upload.onprogress=p=>{if(p.lengthComputable)st.textContent=file.name+': '+Math.round(p.loaded*100/p.total)+'%'};
   x.onload=()=>{const good=x.status<300;st.textContent=good?file.name+' uploaded':file.name+': '+x.responseText;done(good)};
   x.onerror=()=>{st.textContent=file.name+': upload failed';done(false)};x.send(file)})&&ok;
 }
 if(ok)location.reload();
};
document.querySelectorAll('button[data-n]').forEach(b=>b.onclick=async()=>{
 if(!confirm('Delete '+b.dataset.n+'?'))return;
 const r=await fetch(encodeURIComponent(b.dataset.n),{method:'DELETE'});
 if(r.ok)location.reload();else alert(await r.text());
});
</script></body></html>"""
        return Response.html(200, html)
            .header("Cache-Control", "no-store")
            .header("Referrer-Policy", "no-referrer")
            .header("X-Robots-Tag", "noindex")
            .header("X-Content-Type-Options", "nosniff")
            .header("X-Frame-Options", "DENY")
            .header("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src 'self'; connect-src 'self'; form-action ${if (top.isEmpty()) "'none'" else "'self'"}; frame-ancestors 'none'")
    }

    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
}
