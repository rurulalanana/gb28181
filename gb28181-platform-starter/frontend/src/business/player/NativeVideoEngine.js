import { supportsNativeHls } from "./resolvePlayUrls";

/** MP4 和 HLS 使用同一原生视频元素。仅在需要 MSE 时加载 hls.js。 */
export class NativeVideoEngine {
  constructor({ el, url, hls, onBlocked, onReady, onError, onAudioChange }) {
    this.el = el;
    this.url = url;
    this.hls = hls;
    this.onBlocked = onBlocked;
    this.onReady = onReady;
    this.onError = onError;
    this.onAudioChange = onAudioChange;
    this.listeners = [];
  }

  async start() {
    const video = document.createElement("video");
    this.videoEl = video;
    video.playsInline = true;
    video.setAttribute("webkit-playsinline", "");
    video.defaultMuted = true;
    video.muted = true;
    video.controls = true;
    video.style.cssText =
      "width:100%;height:100%;object-fit:contain;display:block";
    this.el.appendChild(video);
    const ready = () => {
      if (this.ready || video.paused || !video.videoWidth) return;
      this.ready = true;
      this.onReady();
      if (video.audioTracks) this.onAudioChange(video.audioTracks.length > 0);
      else if (typeof video.mozHasAudio === "boolean")
        this.onAudioChange(video.mozHasAudio);
    };
    this.listeners.push(
      this.on("playing", ready),
      this.on("timeupdate", ready),
      this.on("error", () => {
        this.onError(
          video.error?.message || "视频加载失败，请检查地址或编码格式"
        );
      })
    );

    if (this.hls && !supportsNativeHls()) {
      const { default: Hls } = await import("hls.js");
      if (this.destroyed) return;
      if (!Hls.isSupported()) throw new Error("当前浏览器不支持 HLS");
      const adapter = new Hls();
      this.adapter = adapter;
      adapter.on(Hls.Events.ERROR, (_, detail) => {
        if (detail.fatal && !this.destroyed)
          this.onError("HLS 播放失败 " + detail.details);
      });
      adapter.on(Hls.Events.MANIFEST_PARSED, () => this.play());
      adapter.attachMedia(video);
      adapter.loadSource(this.url);
    } else {
      video.src = this.url;
      this.play();
    }
  }

  on(event, handler) {
    const video = this.videoEl;
    video.addEventListener(event, handler);
    return () => video.removeEventListener(event, handler);
  }

  play() {
    this.videoEl?.play()?.catch(error => {
      if (this.destroyed || error.name === "AbortError") return;
      if (error.name === "NotAllowedError") this.onBlocked();
      else this.onError(error.message);
    });
  }

  setMuted(muted) {
    this.videoEl.muted = muted;
  }

  destroy() {
    if (this.destroyed) return;
    this.destroyed = true;
    this.listeners.splice(0).forEach(off => off());
    this.adapter?.destroy();
    const video = this.videoEl;
    if (!video) return;
    video.pause();
    video.removeAttribute("src");
    video.load();
    video.remove();
    this.videoEl = null;
  }
}
