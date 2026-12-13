// PrivaTube's player: Video.js 10 with its Neutral skins, plus a theater (wide) button in the video control bar.
import '@videojs/html/video/player';
import '@videojs/html/video/neutral-skin';
import '@videojs/html/audio/player';
import '@videojs/html/audio/neutral-skin';

const KEY = 'privatube-wide';
const wide = () => document.documentElement.classList.contains('pt-wide');
const ICON = '<svg class="media-button-icon" viewBox="0 0 24 24" width="24" height="24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="2">' +
  '<rect x="2.5" y="6" width="19" height="12" rx="2"/><path class="pt-in" d="M7 10.5v3M17 10.5v3"/></svg>';

function setWide(on) {
  document.documentElement.classList.toggle('pt-wide', on);
  try { localStorage.setItem(KEY, on ? '1' : '0'); } catch (e) {}
  document.dispatchEvent(new CustomEvent('privatube-wide', { detail: on }));
}
try { if (localStorage.getItem(KEY) === '1') document.documentElement.classList.add('pt-wide'); } catch (e) {}

// Theater mode, like YouTube's: the player spans the whole window width. Only offered on screens wide enough for it.
class TheaterButton extends HTMLElement {
  connectedCallback() {
    if (this.ready) return;
    this.ready = true;
    this.setAttribute('role', 'button');
    this.tabIndex = 0;
    this.innerHTML = ICON;
    const big = matchMedia('(min-width: 900px)');
    // Not where the player already fills the window (NasSaver's own preview).
    const host = this.getRootNode().host;
    const off = !!(host && host.closest('.no-theater'));
    const sync = () => {
      this.hidden = off || !big.matches;
      this.setAttribute('aria-pressed', String(wide()));
      const label = wide() ? 'Default view (t)' : 'Theater mode (t)';
      this.setAttribute('aria-label', label);
      this.title = label;
    };
    big.addEventListener('change', sync);
    document.addEventListener('privatube-wide', sync);
    this.addEventListener('click', (e) => { e.stopPropagation(); setWide(!wide()); });
    this.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); setWide(!wide()); } });
    sync();
  }
}
customElements.define('privatube-theater', TheaterButton);

// "t" toggles theater mode anywhere on the page, except while typing or where the button is hidden.
document.addEventListener('keydown', (e) => {
  if (e.key !== 't' || e.ctrlKey || e.metaKey || e.altKey) return;
  const el = e.composedPath()[0];
  if (el && (el.isContentEditable || /^(input|textarea|select)$/i.test(el.tagName || ''))) return;
  const skin = document.querySelector('privatube-video-skin');
  const b = skin && skin.shadowRoot && skin.shadowRoot.querySelector('privatube-theater');
  if (!b || b.hidden) return;
  setWide(!wide());
});

// Like YouTube, the keys work anywhere on the page (one player per page), not only while the player has focus.
function pageWideKeys(template) {
  template.content.querySelectorAll('media-hotkey').forEach((h) => h.setAttribute('target', 'document'));
  return template;
}

const Base = customElements.get('video-neutral-skin');
const template = pageWideKeys(Base.template.cloneNode(true));
const fullscreen = template.content.querySelector('media-fullscreen-button.video-controls-fullscreen-button');
if (fullscreen) {
  const b = document.createElement('privatube-theater');
  b.className = 'media-button video-controls-theater-button';
  fullscreen.before(b);
}
class PrivaTubeVideoSkin extends Base {
  static { this.tagName = 'privatube-video-skin'; this.template = template; }
}
customElements.define('privatube-video-skin', PrivaTubeVideoSkin);

const AudioBase = customElements.get('audio-neutral-skin');
class PrivaTubeAudioSkin extends AudioBase {
  static { this.tagName = 'privatube-audio-skin'; this.template = pageWideKeys(AudioBase.template.cloneNode(true)); }
}
customElements.define('privatube-audio-skin', PrivaTubeAudioSkin);
