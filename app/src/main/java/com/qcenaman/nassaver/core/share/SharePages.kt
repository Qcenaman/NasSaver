package com.qcenaman.nassaver.core.share

import com.qcenaman.nassaver.core.fs.Mime
import com.qcenaman.nassaver.core.http.Response
import java.io.File
import java.time.Instant

/**
 * PrivaTube: the pages a share link opens in a browser. They only point at their own link ("?play", "?dl=1", "?notes"
 * and the items under it keep the path) and at PrivaTube's player script, so nothing else on the NAS can be reached.
 * The player is Video.js 10 (Apache-2.0) with a theater button added, built into the app as [PLAYER].
 */
object SharePages {
    /** The player script's address; the name changes with each new build of it, so browsers may keep it for good. */
    const val PLAYER = Shares.PREFIX + Shares.ASSETS + "/player-1.js"

    /** What may be asked for under "/s/_/": the name in the address to the file in the app's web folder. */
    val ASSETS = mapOf("player-1.js" to "privatube-player.js")

    /** One video or song: the player, its name and a Download button, then its description and comments. */
    fun watch(f: File, type: String, note: Notes.Note): Response {
        val name = esc(f.name)
        val audio = type.startsWith("audio/")
        return page(
            name,
            """<div class="stage" id="pl">${media(audio, "?play")}</div>
<div class="info"><h1>$name</h1><div class="row"><span>${Spaces.size(f.length())}</span><span class="sp"></span><a class="btn" href="?dl=1">Download</a></div>
<p id="e" class="err" hidden>Your browser can't play this format. Tap Download instead.</p>${description(note.description)}</div>${comments(note)}
<script>$KEEP_JS$BARE_JS$NOTES_JS
const m=document.getElementById('m'),bad=()=>{document.getElementById('e').hidden=false};
m.addEventListener('error',bad);if(m.error)bad();
keep(()=>m,()=>document.querySelector('h1').textContent)(m);bare(m);</script>""",
        )
    }

    /**
     * A list or folder link: the player for the item picked in the list beside it (below it on phones), going on to the
     * next one by itself; each item's description and comments load when it plays. [intro] is the link's own text.
     */
    fun collection(title: String, items: List<Pair<String, File>>, intro: String): Response {
        val name = esc(title)
        val about = if (intro.isEmpty()) "" else "<div class=\"intro\">${esc(intro)}</div>"
        if (items.isEmpty()) return page(name, "<div class=\"info\"><h1>$name</h1><p class=\"m\">No videos or music here right now.</p>$about</div>")
        val rows = items.joinToString("") { (href, f) ->
            val audio = Mime.of(f.name).startsWith("audio/")
            "<li><a href=\"$href\" data-k=\"${if (audio) "audio" else "video"}\"><span class=\"ic\">${if (audio) "🎵" else "🎬"}</span>" +
                "<span class=\"n\">${esc(f.name)}<small>${Spaces.size(f.length())}</small></span></a></li>"
        }
        val count = items.size.toString() + if (items.size == 1) " item" else " items"
        val (first, file) = items[0]
        return page(
            name,
            """<div class="stage" id="pl"></div>
<div class="info"><h1 id="nm">${esc(file.name)}</h1><div class="row"><span id="sz">${Spaces.size(file.length())}</span><span class="sp"></span><a class="btn" id="dl" href="$first?dl=1">Download</a></div>
<p id="e" class="err" hidden>Your browser can't play this format. Tap Download instead.</p>${description("")}</div>
<aside class="side"><h2>$name</h2><p class="m">$count · ${Spaces.size(items.sumOf { it.second.length() })}</p>$about<ol class="items">$rows</ol></aside>
${comments(null)}<template id="tv">${media(false, null)}</template><template id="ta">${media(true, null)}</template>
<script>$KEEP_JS$BARE_JS$NOTES_JS$LIST_JS</script>""",
            list = true,
        )
    }

    /** A video or song's description and comments as a list page's script loads them: never a commenter's IP. */
    fun notesJson(n: Notes.Note): String = "{\"description\":" + json(n.description) + ",\"comments_on\":" + n.commentsOn +
        ",\"comments\":[" + n.comments.asReversed().joinToString(",") { commentJson(it) } + "]}"

    /** A comment as the page's script adds it: what visitors may see (never the full IP). */
    fun commentJson(c: Notes.Comment) = "{\"name\":" + json(c.shown) + ",\"time\":" + json(iso(c.time)) + ",\"text\":" + json(c.text) + "}"

    /** Video.js with PrivaTube's skins: the video one has the theater button. */
    private fun media(audio: Boolean, src: String?): String {
        val s = src?.let { " src=\"$it\"" }.orEmpty()
        return if (audio) {
            """<div class="song"><div class="art" aria-hidden="true">🎵</div><audio-player><privatube-audio-skin $SKIN><audio id="m" preload="metadata"$s></audio></privatube-audio-skin></audio-player></div>"""
        } else {
            """<video-player><privatube-video-skin $SKIN><video id="m" playsinline preload="metadata"$s></video></privatube-video-skin></video-player>"""
        }
    }

    /** The description box, cut to three lines with a "more" button when long; hidden when there is none. */
    private fun description(text: String) =
        "<div class=\"desc\" id=\"ds\"${if (text.isEmpty()) " hidden" else ""}><div class=\"tx\">${esc(text)}</div>" +
            "<button class=\"more\" type=\"button\">…more</button></div>"

    /**
     * The comments, newest first, with the form to add one, while they're on. [note] null: a list page, whose script
     * fills them in for each item and posts to it.
     */
    private fun comments(note: Notes.Note?): String {
        if (note != null && !note.commentsOn) return ""
        val list = note?.comments.orEmpty().asReversed().joinToString("") { c ->
            "<li><b>${esc(c.shown)}</b><time datetime=\"${iso(c.time)}\">${iso(c.time).replace('T', ' ').take(16)} UTC</time><p>${esc(c.text)}</p></li>"
        }
        val form = if (note != null) " method=\"post\" action=\"?comment\"" else ""
        return """<section id="comments"${if (note == null) " hidden" else ""}><h2>Comments <span id="cn">(${note?.comments?.size ?: 0})</span></h2>
<form id="cf"$form><input name="name" maxlength="${Notes.MAX_NAME}" placeholder="Your name (optional)" autocomplete="nickname">
<textarea name="text" maxlength="${Notes.MAX_TEXT}" rows="2" required placeholder="Write a comment…"></textarea>
<div class="row"><span id="cs"></span><button class="btn pri" type="submit">Post</button></div></form><ol id="cl">$list</ol></section>"""
    }

    private fun page(title: String, body: String, list: Boolean = false): Response = Response.html(
        200,
        """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer"><meta name="robots" content="noindex"><title>$title · PrivaTube</title><style>$CSS</style>
<script type="module" src="$PLAYER"></script></head>
<body${if (list) " class=\"list\"" else ""}><header>$BRAND</header><main>$body</main></body></html>""",
    )
        .header("X-Content-Type-Options", "nosniff")
        .header("X-Robots-Tag", "noindex")
        .header("Cache-Control", "private, no-store")
        .header("Referrer-Policy", "no-referrer")
        .header("X-Frame-Options", "DENY")
        .header(
            "Content-Security-Policy",
            "default-src 'none'; media-src 'self'; connect-src 'self'; img-src 'self' data:; style-src 'unsafe-inline'; " +
                "script-src 'self' 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'",
        )

    private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()

    private fun json(s: String) = buildString {
        append('"')
        for (ch in s) {
            when {
                ch == '"' || ch == '\\' -> append('\\').append(ch)
                ch == '\n' -> append("\\n")
                ch.code < 32 || ch == '<' -> append("\\u%04x".format(ch.code))
                else -> append(ch)
            }
        }
        append('"')
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    /** The player's colours: PrivaTube blue, square corners inside the rounded stage. */
    private const val SKIN = "style=\"--media-accent-color:#2563eb;--media-accent-text-color:#fff;--media-border-radius:0\""

    /** The PrivaTube mark: a padlock whose body is a play button. */
    private const val BRAND = """<div class="brand"><svg viewBox="0 0 24 28" width="22" height="26" aria-hidden="true">""" +
        """<path d="M7 12V8a5 5 0 0 1 10 0v4" fill="none" stroke="#9ca3af" stroke-width="2.4" stroke-linecap="round"/>""" +
        """<rect x="2" y="11" width="20" height="16" rx="5" fill="#2563eb"/><path d="M10 15.5v7l6-3.5z" fill="#fff"/></svg>""" +
        """<span>PrivaTube</span></div>"""

    /** Like YouTube's watch page: the player on top (full width in theater mode), a list beside it, details below. */
    private const val CSS = """
:root{color-scheme:dark;--bg:#0f1115;--box:#1f232b;--fg:#e5e7eb;--muted:#9ca3af;--line:#2a2f37;--accent:#2563eb;--bad:#f87171}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--fg);font:15px/1.5 system-ui,-apple-system,Segoe UI,Roboto,sans-serif}
header{display:flex;align-items:center;height:56px;padding:0 20px}
.brand{display:flex;align-items:center;gap:8px;font-size:18px;font-weight:700;letter-spacing:-.2px}.brand svg{flex:none}
main{max-width:1280px;margin:0 auto;padding:0 20px 40px;display:grid;gap:0 24px;grid-template-columns:minmax(0,1fr);align-items:start}
.list main{grid-template-columns:minmax(0,1fr) 360px;grid-template-rows:auto auto 1fr}
.stage{grid-column:1;border-radius:12px;overflow:hidden;background:#000}
.info{grid-column:1;min-width:0}
.side{grid-column:2;grid-row:1/span 3;min-width:0}
#comments{grid-column:1;min-width:0}
.pt-wide .stage{grid-column:1/-1;width:100vw;margin-left:calc(50% - 50vw);border-radius:0}
.pt-wide .side{grid-row:2/span 2;margin-top:12px}
.stage video-player,.stage audio-player{display:block}
.stage video{display:block;width:100%;aspect-ratio:16/9;max-height:calc(100vh - 170px);background:#000}
.pt-wide .stage video{max-height:calc(100vh - 110px)}
.song{display:flex;flex-direction:column;gap:14px;padding:18px;background:linear-gradient(135deg,#1e3a8a,#0f1115 70%)}
.song .art{display:flex;align-items:center;justify-content:center;aspect-ratio:16/6;max-height:40vh;font-size:72px}
h1{font-size:20px;line-height:1.3;margin:12px 0 4px;overflow-wrap:anywhere}
.row{display:flex;gap:12px;align-items:center;flex-wrap:wrap;color:var(--muted)}.row .sp{flex:1}
.btn{display:inline-block;padding:8px 16px;border:0;border-radius:18px;background:var(--box);color:var(--fg);font:inherit;font-weight:600;text-decoration:none;cursor:pointer}
.btn:hover{background:var(--line)}.btn.pri{background:var(--accent);color:#fff}
.err{color:var(--bad);margin:10px 0 0}
.desc{margin:12px 0 0;padding:12px 14px;border-radius:12px;background:var(--box)}
.desc .tx{white-space:pre-wrap;overflow-wrap:anywhere}
.desc.clip .tx{display:-webkit-box;-webkit-line-clamp:3;-webkit-box-orient:vertical;overflow:hidden}
.desc .more{display:none;margin-top:4px;padding:0;border:0;background:none;color:var(--fg);font:inherit;font-weight:600;cursor:pointer}.desc.clip .more{display:block}
#comments{margin-top:24px}#comments h2{font-size:18px;margin:0 0 12px}
#comments input,#comments textarea{display:block;width:100%;margin:0 0 8px;padding:9px 11px;border:1px solid var(--line);border-radius:8px;background:var(--bg);color:inherit;font:inherit}
#cs{color:var(--muted);flex:1}#cl{list-style:none;padding:0;margin:16px 0 0}
#cl li{padding:10px 0}#cl time{color:var(--muted);font-size:13px;margin-left:6px}#cl p{margin:2px 0 0;white-space:pre-wrap;overflow-wrap:anywhere}
.side h2{font-size:17px;margin:0;overflow-wrap:anywhere}.side .m{color:var(--muted);margin:0 0 8px}
.side .intro{margin:0 0 10px;padding:10px 12px;border-radius:12px;background:var(--box);white-space:pre-wrap;overflow-wrap:anywhere}
.items{list-style:none;padding:0;margin:0;max-height:calc(100vh - 150px);overflow:auto}
.items a{display:flex;gap:12px;align-items:center;padding:8px;border-radius:10px;color:inherit;text-decoration:none}
.items a:hover,.items a.on{background:var(--box)}
.items .ic{width:96px;aspect-ratio:16/9;border-radius:8px;background:var(--line);display:flex;align-items:center;justify-content:center;font-size:24px;flex:none}
.items a.on .ic{background:var(--accent)}
.items .n{flex:1;min-width:0;overflow-wrap:anywhere;font-weight:600}.items small{display:block;font-weight:400;color:var(--muted)}
:focus-visible{outline:3px solid var(--fg);outline-offset:2px}
@media (max-width:999px){.list main{grid-template-columns:minmax(0,1fr);grid-template-rows:none}.side,.pt-wide .side{grid-column:1;grid-row:auto;margin-top:20px}.items{max-height:none}}
@media (max-width:600px){header{height:48px;padding:0 12px}main{padding:0 0 32px}.stage{border-radius:0}.info,.side,#comments{padding:0 12px}.stage video{max-height:none}}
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

    /** Should the player script not load (very old browser, lost connection), the browser's own controls appear. */
    private const val BARE_JS = """
const bare=v=>setTimeout(()=>{if(!customElements.get('privatube-video-skin'))v.controls=true},5000);
"""

    /**
     * N: the description and comments. Local times, "more" for a long description, the name remembered on this device,
     * and posting without reloading (so the video keeps playing) to N.base, the item playing.
     */
    private const val NOTES_JS = """
const N=(()=>{const f=document.getElementById('cf'),cl=document.getElementById('cl'),cs=document.getElementById('cs'),cn=document.getElementById('cn'),ds=document.getElementById('ds'),sec=document.getElementById('comments');
const when=t=>{const d=new Date(t);return isNaN(d)?t:d.toLocaleString()};
const row=c=>{const li=document.createElement('li'),b=document.createElement('b'),t=document.createElement('time'),p=document.createElement('p');b.textContent=c.name;t.dateTime=c.time;t.textContent=when(c.time);p.textContent=c.text;li.append(b,t,p);return li};
const clip=()=>{if(!ds||ds.hidden)return;const t=ds.querySelector('.tx');ds.classList.add('clip');if(t.scrollHeight<=t.clientHeight+2)ds.classList.remove('clip')};
const o={base:'',show(j){if(ds){ds.querySelector('.tx').textContent=j?j.description:'';ds.hidden=!(j&&j.description);clip()}
if(sec){sec.hidden=!(j&&j.comments_on);cl.replaceChildren(...(j?j.comments.map(row):[]));cn.textContent='('+cl.children.length+')';cs.textContent=''}}};
document.querySelectorAll('time[datetime]').forEach(t=>{t.textContent=when(t.dateTime)});
if(ds){ds.querySelector('.more').onclick=()=>ds.classList.remove('clip');clip()}
if(!f)return o;const nm=f.elements.name,tx=f.elements.text;
try{nm.value=localStorage.getItem('privatube-name')||''}catch(x){}
f.addEventListener('submit',async ev=>{ev.preventDefault();cs.textContent='Posting…';
try{try{localStorage.setItem('privatube-name',nm.value.trim())}catch(x){}
const r=await fetch(o.base+'?comment',{method:'POST',headers:{'Accept':'application/json','Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({name:nm.value,text:tx.value})});
const j=await r.json().catch(()=>({}));if(!r.ok)throw new Error(j.error||'Could not post the comment.');
cl.prepend(row(j));tx.value='';cs.textContent='';cn.textContent='('+cl.children.length+')'}catch(e){cs.textContent=e.message}});
return o})();
"""

    /** Builds the player for each item (a video or a song), moves on when one ends, and loads the item's notes. */
    private const val LIST_JS = """
const L=[...document.querySelectorAll('.items a')],pl=document.getElementById('pl'),e=document.getElementById('e'),nm=document.getElementById('nm'),sz=document.getElementById('sz'),dl=document.getElementById('dl');
let m=null,cur=-1;
const step=d=>{const i=cur+d;if(i<0||i>=L.length)return false;pick(i,true);return true};
const K=keep(()=>m,()=>nm.textContent,()=>step(1),()=>step(-1));
function pick(i,go){const a=L[i],k=a.dataset.k,h=a.getAttribute('href');cur=i;L.forEach(x=>x.classList.toggle('on',x===a));
if(!m||m.tagName.toLowerCase()!==k){pl.replaceChildren(document.getElementById(k==='audio'?'ta':'tv').content.cloneNode(true));m=pl.querySelector('#m');
m.addEventListener('error',()=>{e.hidden=false});m.addEventListener('ended',()=>step(1));K(m);bare(m)}
e.hidden=true;m.src=h+'?play';nm.textContent=a.querySelector('.n').firstChild.textContent;sz.textContent=a.querySelector('small').textContent;dl.href=h+'?dl=1';
try{history.replaceState(null,'','#'+(i+1))}catch(x){}
N.base=h;N.show(null);fetch(h+'?notes',{headers:{'Accept':'application/json'}}).then(r=>r.ok?r.json():null).then(j=>{if(cur===i&&j)N.show(j)}).catch(()=>{});
if(go)m.play().catch(()=>{})}
L.forEach((a,i)=>a.addEventListener('click',ev=>{ev.preventDefault();pick(i,true);pl.scrollIntoView({block:'nearest'})}));
const h0=parseInt(location.hash.slice(1),10);pick(h0>0&&h0<=L.length?h0-1:0,false);
"""
}
