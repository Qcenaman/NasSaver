package com.qcenaman.nassaver.core.share

import com.qcenaman.nassaver.core.fs.Mime
import com.qcenaman.nassaver.core.http.Response
import java.io.File

/**
 * The pages a share link opens in a browser. They only point at their own link ("?play", "?dl=1" and the items under it
 * keep the path), so nothing else on the NAS can be reached from them.
 */
object SharePages {
    /** One video or song: a player and a Download button. */
    fun watch(f: File, type: String): Response {
        val name = esc(f.name)
        val tag = if (type.startsWith("audio/")) "audio" else "video"
        return page(
            name,
            """<h1>$name</h1><p>${Spaces.size(f.length())}</p>
<$tag id="m" controls playsinline preload="metadata" src="?play"></$tag>
<p id="e" class="err" hidden>Your browser can't play this format. Tap Download instead.</p>
<a class="btn" href="?dl=1">Download</a><script>$KEEP_JS
const m=document.getElementById('m'),bad=()=>{document.getElementById('e').hidden=false};
m.addEventListener('error',bad);if(m.error)bad();
keep(()=>m,()=>document.querySelector('h1').textContent)(m);
</script>""",
        )
    }

    /** A list or folder link: a player for the item picked in the list below it, going on to the next one by itself. */
    fun collection(title: String, items: List<Pair<String, File>>): Response {
        val name = esc(title)
        if (items.isEmpty()) return page(name, "<h1>$name</h1><p>No videos or music here right now.</p>")
        val rows = items.joinToString("") { (href, f) ->
            val audio = Mime.of(f.name).startsWith("audio/")
            "<li><a href=\"$href\" data-k=\"${if (audio) "audio" else "video"}\"><span class=\"ic\">${if (audio) "🎵" else "🎬"}</span>" +
                "<span class=\"n\">${esc(f.name)}</span><small>${Spaces.size(f.length())}</small></a></li>"
        }
        val count = items.size.toString() + if (items.size == 1) " item" else " items"
        return page(
            name,
            """<h1>$name</h1><p>$count · ${Spaces.size(items.sumOf { it.second.length() })}</p>
<div id="pl"><video id="m" controls playsinline preload="metadata"></video></div>
<div class="now"><span id="nm"></span><a id="dl" class="btn sm" href="${items[0].first}?dl=1">Download</a></div>
<p id="e" class="err" hidden>Your browser can't play this format. Tap Download instead.</p>
<ol class="items">$rows</ol><script>$KEEP_JS$LIST_JS</script>""",
        )
    }

    private fun page(title: String, body: String): Response = Response.html(
        200,
        """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer"><meta name="robots" content="noindex"><title>$title · PrivaTube</title><style>$CSS</style></head>
<body><div class="card">$BRAND$body</div></body></html>""",
    )
        .header("X-Content-Type-Options", "nosniff")
        .header("X-Robots-Tag", "noindex")
        .header("Cache-Control", "private, no-store")
        .header("Referrer-Policy", "no-referrer")
        .header("X-Frame-Options", "DENY")
        .header(
            "Content-Security-Policy",
            "default-src 'none'; media-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; " +
                "form-action 'none'; base-uri 'none'; frame-ancestors 'none'",
        )

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    /** The PrivaTube mark: a padlock whose body is a play button. */
    private const val BRAND = """<div class="brand"><svg viewBox="0 0 24 28" width="22" height="26" aria-hidden="true">""" +
        """<path d="M7 12V8a5 5 0 0 1 10 0v4" fill="none" stroke="#9ca3af" stroke-width="2.4" stroke-linecap="round"/>""" +
        """<rect x="2" y="11" width="20" height="16" rx="5" fill="#2563eb"/><path d="M10 15.5v7l6-3.5z" fill="#fff"/></svg>""" +
        """<span>PrivaTube</span></div>"""

    private const val CSS = """
:root{color-scheme:dark;--bg:#0f1115;--card:#181b21;--fg:#e5e7eb;--muted:#9ca3af;--line:#2a2f37;--accent:#2563eb;--bad:#f87171}
body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.5 system-ui,sans-serif;display:flex;min-height:100vh;align-items:center;justify-content:center}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:20px;width:min(1100px,calc(100vw - 32px));box-sizing:border-box;margin:16px 0}
h1{font-size:20px;margin:0 0 2px;overflow-wrap:anywhere}p{color:var(--muted);margin:0 0 14px}
video{display:block;width:100%;max-height:70vh;background:#000;border-radius:10px}audio{display:block;width:100%}
a.btn{display:block;margin-top:16px;padding:11px;border-radius:8px;background:var(--accent);color:#fff;font-weight:600;text-align:center;text-decoration:none}
:focus-visible{outline:3px solid var(--fg);outline-offset:3px}.err{color:var(--bad);margin:12px 0 0}
.now{display:flex;gap:12px;align-items:center;margin-top:12px}.now span{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-weight:600}
a.btn.sm{margin:0;padding:8px 18px;flex:none}
.items{list-style:none;padding:0;margin:14px 0 0;max-height:45vh;overflow:auto;border-top:1px solid var(--line)}
.items a{display:flex;gap:12px;align-items:center;padding:10px;border-radius:8px;color:inherit;text-decoration:none}
.brand{display:flex;align-items:center;gap:8px;margin:0 0 14px;font-size:17px;font-weight:700;letter-spacing:-.2px}.brand svg{flex:none}
.items a:hover,.items a.on{background:var(--line)}.items .n{flex:1;min-width:0;overflow-wrap:anywhere}.items small{color:var(--muted);flex:none}
"""

    /**
     * keep(media, title, next, previous) returns hook(element). Keeps playing when the screen goes off or another app
     * comes up: phone browsers pause a video in the background, so then an audio-only copy carries on from the same
     * moment, and the video takes over again when the page is back. Sets up the phone's media controls (lock screen,
     * notification) and, where the browser offers it, the floating picture-in-picture window.
     */
    private const val KEEP_JS = """
function keep(get,title,next,prev){
let want=false,bg=null;const ms=navigator.mediaSession,now=()=>bg||get();
const meta=()=>{if(ms&&window.MediaMetadata)try{ms.metadata=new MediaMetadata({title:title(),artist:'PrivaTube'})}catch(x){}};
const drop=()=>{if(bg){bg.pause();bg=null}};
const later=()=>setTimeout(()=>{const w=get();if(document.hidden&&w.paused&&w.tagName==='VIDEO'){want=true;carry(w)}},800);
function carry(v){if(bg)return;const t=v.currentTime,a=new Audio(v.currentSrc||v.src);bg=a;a.currentTime=t;
a.addEventListener('loadedmetadata',()=>{if(Math.abs(a.currentTime-t)>1)a.currentTime=t},{once:true});
a.addEventListener('ended',()=>{if(bg===a)bg=null;if(next&&next())later();else want=false});
a.play().catch(()=>{if(bg===a)bg=null})}
const ok=v=>v.paused&&!v.ended&&v.tagName==='VIDEO'&&document.pictureInPictureElement!==v;
// When the screen goes off the browser pauses before it hides the page: a pause counts as yours only if the page is still in view a moment later.
function hook(v){if(v.kept)return;v.kept=1;
v.addEventListener('play',()=>{want=true;meta()});
v.addEventListener('pause',()=>{if(document.hidden){if(want&&ok(v))carry(v);return}
setTimeout(()=>{if(!document.hidden)want=false;else if(want&&ok(v))carry(v)},500)})}
document.addEventListener('visibilitychange',()=>{const v=get();if(document.hidden){if(want&&!bg&&ok(v))carry(v);return}
if(!bg)return;const a=bg;bg=null;
if((v.currentSrc||v.src)===(a.currentSrc||a.src))v.currentTime=a.currentTime;a.pause();v.play().catch(()=>{})});
if(ms){const h=(n,f)=>{try{ms.setActionHandler(n,f)}catch(x){}};
h('play',()=>now().play());h('pause',()=>{want=false;now().pause()});
h('seekbackward',d=>{const x=now();x.currentTime=Math.max(0,x.currentTime-(d.seekOffset||10))});
h('seekforward',d=>{const x=now();x.currentTime=x.currentTime+(d.seekOffset||10)});
h('seekto',d=>{now().currentTime=d.seekTime});
if(next)h('nexttrack',()=>{drop();if(next())later()});
if(prev)h('previoustrack',()=>{drop();if(prev())later()});
h('enterpictureinpicture',()=>{const v=get();if(v.tagName==='VIDEO'&&!bg&&v.requestPictureInPicture)v.requestPictureInPicture().catch(()=>{})})}
return hook}
"""

    // Swaps the player between <video> and <audio> as needed and moves on to the next item when one ends.
    private const val LIST_JS = """
const L=[...document.querySelectorAll('.items a')],e=document.getElementById('e'),nm=document.getElementById('nm'),dl=document.getElementById('dl');
let m=document.getElementById('m'),cur=0;
const step=d=>{const i=cur+d;if(i<0||i>=L.length)return false;pick(i,true);return true};
const K=keep(()=>m,()=>nm.textContent,()=>step(1),()=>step(-1));
function hook(){m.addEventListener('error',()=>{e.hidden=false});m.addEventListener('ended',()=>step(1));K(m);}
function pick(i,go){cur=i;const a=L[i],k=a.dataset.k,h=a.getAttribute('href');L.forEach(x=>x.classList.toggle('on',x===a));
if(m.tagName.toLowerCase()!==k){const n=document.createElement(k);n.id='m';n.controls=true;n.preload='metadata';n.setAttribute('playsinline','');m.replaceWith(n);m=n;hook();}
e.hidden=true;m.src=h+'?play';nm.textContent=a.querySelector('.n').textContent;dl.href=h+'?dl=1';if(go)m.play().catch(()=>{});}
hook();L.forEach((a,i)=>a.addEventListener('click',ev=>{ev.preventDefault();pick(i,true);document.getElementById('pl').scrollIntoView({block:'nearest'});}));
pick(0,false);
"""
}
