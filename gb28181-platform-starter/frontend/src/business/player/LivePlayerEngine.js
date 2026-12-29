/**
 * LivePlayer 引擎适配层：全局脚本加载组件，createVNode + render 命令式挂载。
 *
 * 不能 npm import：UMD 里混有 require("vue") 与 require("util")，
 * Vite 优化后报 TypeError: isFunction is not a function，整个应用白屏。
 * 先挂 window.Vue 再注入组件脚本，UMD 自执行时就要读它。
 *
 * @module LivePlayerEngine
 */

import * as Vue from "vue";
import { createVNode, render as vueRender } from "vue";

/** 组件脚本地址（构建后进 jar 的 static/js/）。 */
const COMPONENT_SRC = "/js/liveplayer-component.min.js";

/** 铺满容器的样式 id（模块级只注入一次）。 */
const FILL_STYLE_ID = "lp-fill-style";

/**
 * 注入「铺满容器」样式（幂等，模块级只注入一次）。
 *
 * aspect 默认按 16:9 算 padding-bottom，电视墙格子比例不同必然留黑边；
 * aspect="100%" 在 home/全屏切换重建结构后仍会被 video-js 的 height:auto 拉塌，
 * 所以用 CSS 把整条链路拉满。
 */
function ensureFillStyle() {
  if (typeof document === "undefined") return;
  if (document.getElementById(FILL_STYLE_ID)) return;
  const style = document.createElement("style");
  style.id = FILL_STYLE_ID;
  style.textContent = `
/*
 * 宿主必须严格等于父容器高度：引擎的 min-height:180px 兜底在 150px 的电视墙格子里
 * 会撑破父容器，控制栏被 .video-box 的 overflow:hidden 裁成「看得见点不动」。
 * height:100% 撑满、max-height:100% 禁止超出。
 */
.lp-fill {
  height: 100%;
  max-height: 100%;
  min-height: 0;
}
.lp-fill .player-wrapper,
.lp-fill .video-slot,
.lp-fill .video-wrapper {
  width: 100%;
  height: 100%;
  /* 覆盖组件按 aspect 算出的 padding-bottom 占位 */
  padding-bottom: 0 !important;
}
/*
 * .video-slot 排在控制栏之后，height:100% 会盖住控制栏吃掉点击。
 * 电视墙不往 slot 放内容，直接禁止命中；要放内容时给内部元素单独设 pointer-events。
 */
.lp-fill .video-slot {
  pointer-events: none;
}
.lp-fill .video-js,
.lp-fill .video-js.vjs-fluid {
  width: 100% !important;
  height: 100% !important;
  padding-top: 0 !important;
}
/* .video-slot/.video-water/.video-zoom 排在控制栏之后，给控制栏 z-index 保证点得动 */
.lp-fill .vjs-control-bar {
  margin-bottom: 0;
  z-index: 5;
}
/*
 * 等比显示：组件在 stretch_=true 时内联 object-fit:fill 会拉变形，
 * 这里固定 contain；用户点 STR 时组件内联 fill 仍可覆盖（内联优先）。
 */
.lp-fill video {
  width: 100%;
  height: 100%;
  object-fit: contain;
}
/*
 * 不可拖动的流隐藏进度条与时间。
 *
 * 直播与设备回放都是主动推上来的实时流，没有可 seek 的时间轴。video.js 在
 * seekable() 为空时自动 hide，控制栏宽度会在播放前后跳变；时间数字也不是真实进度。
 * 只对显式传 hideProgress 的实例生效，云端录像 MP4 保留进度条。
 */
.lp-no-seek .vjs-progress-control,
.lp-no-seek .vjs-current-time,
.lp-no-seek .vjs-duration,
.lp-no-seek .vjs-time-divider,
.lp-no-seek .vjs-remaining-time {
  display: none !important;
}
/* 进度条隐藏后由 spacer 占剩余空间，否则按钮全挤到左侧 */
.lp-no-seek .vjs-custom-control-spacer {
  display: block !important;
  flex: 1 1 auto;
}
/*
 * 窄容器（电视墙格子）：缩小按钮、隐去拉伸/截图/LIVE。
 *
 * video.js 按钮宽 4em（14px → 56px），5 个按钮需 280px；4/6/9/16 分屏的格子
 * 只有 180~250px，实测全屏按钮超出右边界 127px。容器窄于 420px 时按钮缩到
 * 2.8em（≈39px，5×39=195px 能放下）。用容器查询而非媒体查询：格子宽度取决于分屏数，
 * 与窗口宽度无关（1080p 下 16 分屏每格也才 250px）。
 */
.lp-fill {
  container-type: inline-size;
}

@container (max-width: 420px) {
  .lp-fill .vjs-control-bar .vjs-control {
    width: 2.8em;
  }
  .lp-fill .vjs-control-bar .vjs-snapshot-control,
  .lp-fill .vjs-control-bar .live-player-stretch-btn {
    display: none !important;
  }
  /* 窄容器放不下 "LIVE"/"Stream Type" 那串文字 */
  .lp-fill .vjs-control-bar .vjs-live-control {
    display: none !important;
  }
}
`;
  document.head.appendChild(style);
}

/** 模块级加载 Promise：多实例共享同一次脚本加载。 */
let componentPromise = null;

/** videojs 全局是否就绪（首次播放时按顺序加载 UMD 脚本）。 */
export function isLivePlayerAvailable() {
  return typeof window !== "undefined" && typeof window.videojs === "function";
}

/**
 * 从 UMD 导出里取组件：webpack 把入口导出赋给 window.LivePlayer，
 * 源文件是 export default，拿到的是 { default: Component }。
 * 直接当组件用会报 Component is missing template or render function。
 */
function unwrapComponent(mod) {
  if (!mod) return null;
  if (typeof mod === "function" || mod.render || mod.setup || mod.template)
    return mod;
  return mod.default || null;
}

/**
 * 给 flv 源处理器补 canPlayType。
 *
 * videojs-flvjs 只注册了 canHandleSource/handleSource，video.js 9 逐个调
 * canPlayType 时会抛 r[n].canPlayType is not a function，<source type="video/x-flv">
 * 被判成不支持的源，画面永远不出。已有 canPlayType 的处理器不动（幂等）。
 */
function patchFlvSourceHandler() {
  try {
    const vjs = window.videojs;
    if (!vjs || typeof vjs.getTech !== "function") return;
    const tech = vjs.getTech("Html5");
    const list = (tech && tech.sourceHandlers) || [];
    for (let i = 0; i < list.length; i++) {
      const h = list[i];
      // 原生处理器本来就有 canPlayType，这里只补缺的那一个（flvjs）
      if (!h || typeof h.canPlayType === "function") continue;
      h.canPlayType = src => {
        const type = typeof src === "string" ? src : (src && src.type) || "";
        return /flv/i.test(type) ? "probably" : "";
      };
    }
  } catch {
    // 兼容层失败不该拖垮起播流程
  }
}

/**
 * 确保 LivePlayer 组件可用（幂等）。
 *
 * 顺序关键：先把 Vue 挂到 window，再注入组件脚本 —— UMD 自执行时就读 window.Vue。
 *
 * @returns {Promise<any>} Vue 组件对象
 */
function loadClassicScript(src) {
  return new Promise((resolve, reject) => {
    const script = document.createElement("script");
    script.src = src;
    script.onload = resolve;
    script.onerror = () => {
      script.remove();
      reject(new Error("播放器脚本加载失败 " + src));
    };
    document.head.appendChild(script);
  });
}

export function ensureLivePlayerComponent() {
  if (typeof window === "undefined")
    return Promise.reject(new Error("非浏览器环境"));
  const cached = unwrapComponent(window.LivePlayer);
  if (cached) {
    patchFlvSourceHandler();
    return Promise.resolve(cached);
  }
  if (componentPromise) return componentPromise;

  componentPromise = (async () => {
    if (!isLivePlayerAvailable()) {
      await loadClassicScript("/js/liveplayer-lib.min.js");
      if (!isLivePlayerAvailable()) throw new Error("播放器基础库未就绪");
    }
    patchFlvSourceHandler();
    window.Vue = Vue;
    await loadClassicScript(COMPONENT_SRC);
    patchFlvSourceHandler();
    const comp = unwrapComponent(window.LivePlayer);
    if (!comp) throw new Error("组件脚本加载后未暴露可用的 LivePlayer 组件");
    return comp;
  })().catch(e => {
    componentPromise = null;
    throw e;
  });

  return componentPromise;
}

/**
 * LivePlayer 引擎实例。接口贴近 WsFlvStream（构造 + start + destroy）。
 *
 * FLV 通路 hasaudio 必须显式 false：flv.js 把 G.711/AAC 塞进 MSE 会被 Chrome 拒收
 * （G.711A: Unsupported audio codec idx: 7；AAC: code=4 ... kUnsupportedConfig），
 * 整路流播不出来。关掉后实测 1015ms 起播、211 帧丢 3 帧。
 * 声音交给 WebRTC（PCMA 透传）。
 */
export class LivePlayerEngine {
  /**
   * @param {object} opts
   * @param {string} opts.url 播放地址
   * @param {HTMLElement} opts.el 宿主元素
   * @param {boolean} [opts.hasAudio] 让播放器处理音频；FLV 通路必须保持默认 false
   * @param {Function} [opts.onBlocked] 浏览器要求用户点击播放
   */
  constructor({
    url,
    el,
    muted = true,
    hasAudio = false,
    webrtc = false,
    controls = true,
    hideProgress = false,
    debug = false,
    onBlocked,
    onError,
    onReady,
    onAudioChange,
    onDebug
  }) {
    this.url = url;
    this.el = el;
    this.muted = muted;
    /** 音轨存在性回调（`true/false`），只在结论变化时触发一次。 */
    this.onAudioChange = onAudioChange || (() => {});
    /** 已上报过的音轨结论，null = 还没测出来。 */
    this._audioKnown = null;
    this._audioTimer = null;
    this.hasAudio = hasAudio;
    this.webrtc = webrtc;
    this.controls = controls;
    this.hideProgress = hideProgress;
    this.onBlocked = onBlocked;
    this.debug = debug;
    this.onError = onError || (() => {});
    this.onReady = onReady || (() => {});
    this.onDebug = onDebug || (() => {});

    this.destroyed = false;
    this.listeners = [];
    this.failed = false;
    this.vnode = null;
    this.videoEl = null;
    this._readyFired = false;
    /** 提示性信息（不致命）。 */
    this.lastNotice = null;
    this.lastError = null;
  }

  _dbg(stage, extra) {
    try {
      this.onDebug(stage, extra);
    } catch {
      // 忽略诊断回调自身异常
    }
  }

  /**
   * 开始播放。
   *
   * @returns {Promise<boolean>} true = 组件已挂载（起播与否由 onReady 通知）
   */
  async start() {
    if (this.destroyed) return false;
    let Component;
    try {
      Component = await ensureLivePlayerComponent();
      this._dbg("component-ready", { type: typeof Component });
    } catch (e) {
      this._fail(String(e && e.message));
      return false;
    }
    if (this.destroyed) return false;
    if (!this.el) {
      this._fail("播放器容器未就绪");
      return false;
    }

    /*
     * 容器必须有非零尺寸：0×0 时 video.js 不报错，但不会触发 playing。
     * 兜底高度取 min(180, 父容器高)——硬写 180px 会撑破 150px 的电视墙格子，
     * .video-box 的 overflow:hidden 会把控制栏裁到「看得见点不动」。
     */
    if (!this.el.clientWidth || !this.el.clientHeight) {
      const parentH = this.el.parentElement
        ? this.el.parentElement.clientHeight
        : 0;
      this._dbg("container-zero-size", {
        w: this.el.clientWidth,
        h: this.el.clientHeight,
        parentH
      });
      this.el.style.width = this.el.style.width || "100%";
      this.el.style.height = this.el.style.height || "100%";
      // 父容器也为 0（布局未完成）时给 180，让 video.js 能初始化
      const minH = parentH > 0 ? Math.min(180, parentH) : 180;
      if (!this.el.style.minHeight) this.el.style.minHeight = minH + "px";
    }

    if (!this.el || this.destroyed) return false;
    ensureFillStyle();
    // 在引擎层加 class：useLivePlayer 与旧调用方都走这里，样式必须一致
    this.el.classList.add("lp-fill");
    // 实时流没有可 seek 的时间轴，进度条只会让控制栏宽度跳变
    if (this.hideProgress) {
      this.el.classList.add("lp-no-seek");
    }

    const vnode = createVNode(Component, {
      videoUrl: this.url,
      raw: false,
      live: true,
      muted: this.muted,
      // 跳过按 16:9 算 padding-bottom 的分支，直接给内层 100%×100%
      aspect: "100%",
      /*
       * 不要在这里传 {@code webrtc} —— 组件的 props 里没有它。
       *
       * <p>组件判断「是不是 WebRTC」用的是自己的 computed：
       * {@code webrtc:function(){return 0===(this.src||"").indexOf("webrtc")}}，
       * 即按 {@code videoUrl} 的前缀自动判定。传进来的同名属性只会落到
       * {@code $attrs}，既不生效也不报错，容易被误读成「已经显式指定过了」。
       *
       * <p>实测确认（2026-11-12，PlaybackView + WebRTC 回放）：
       * <pre>
       *   player.options_.techOrder = ["webrtc","html5"]
       *   player.techName_          = "Webrtc"
       *   video.srcObject           = MediaStream（audio + video 两轨）
       * </pre>
       * 也就是说这条通路本来就走的 Webrtc tech。
       *
       * <p>控制台里每次起播会有一条
       * {@code GET webrtc://... net::ERR_UNKNOWN_URL_SCHEME} ——
       * 那是 video.js 在 tech 就绪前把地址当普通 src 试了一次，<b>无害</b>，
       * 与「WebRTC 不可用」无关。排障时别看 {@code video.src}（它是 null），
       * 要看 {@code video.srcObject}。
       */
      /*
       * FLV 通路必须显式 false（原因见类注释）；
       * WebRTC 不能传 false：PCMA/PCMU 由浏览器原生解码，关掉就变成无声播放。
       */
      hasaudio: this.webrtc || this.hasAudio ? undefined : false,
      autoplay: true,
      debug: this.debug,
      /*
       * WebRTC 通路传 0：keepalive DataChannel 每 3 秒 ping，而 ZLM 应答不带 SCTP，
       * channel 必然 close，tech 抛 send channel closed 后整段重建播放器
       * （实测起播后 1~5 秒画面被掐断重来）。真断流由 liveInterval 与上层看门狗兜底。
       */
      reloadInterval: 0,
      fluent: true,
      // 保持原始宽高比；stretch:true 等效 object-fit:fill，会拉变形
      stretch: false,
      controls: this.controls,
      onError: e => this._onErrorEvent(e),
      onMessage: m => {
        this.lastNotice =
          typeof m === "string" ? m : JSON.stringify(m).slice(0, 120);
        this._dbg("component-message", {
          m: String(this.lastNotice).slice(0, 100)
        });
      }
    });
    vnode.appContext = null;
    this.vnode = vnode;
    try {
      vueRender(vnode, this.el);
      this._dbg("rendered", { htmlLen: this.el.innerHTML.length });
    } catch (e) {
      this._fail("渲染 LivePlayer 失败：" + (e && e.message));
      return false;
    }
    // tech 的 video 会在异步初始化时替换。首帧前观察节点，及时接管错误事件。
    this._observer = new MutationObserver(() => {
      this._bindVideoEvents();
      this._bindTransport();
    });
    this._observer.observe(this.el, { childList: true, subtree: true });
    this._bindVideoEvents();
    this._startReadyWatchdog();
    return true;
  }

  // video.js 的通用 error 可能没有错误码。直接订阅当前 tech 的明确失败，
  // 例如 FLV 404、WebRTC 协商被拒，避免一直等到首帧超时。
  _bindTransport() {
    if (this.destroyed || this.failed) return;
    const tech = this.vjsPlayer()?.tech_;
    const transport = this.webrtc ? tech : tech?.flvPlayer;
    if (!transport?.on || this._transport === transport) return;
    this._transport = transport;
    const event = this.webrtc
      ? "error"
      : window.flvjs?.Events?.ERROR || "error";
    const failed = reason => {
      if (this._transport !== transport) return;
      if (!this.webrtc) this._fail("FLV 加载或解码失败");
      else if (
        /^(set rtc remote sdp failed|post rtc status|ice disconnected)/.test(
          reason?.name
        )
      )
        this._fail("WebRTC 连接失败");
    };
    transport.on(event, failed);
    this.listeners.push(() => transport.off?.(event, failed));
  }

  _bindVideoEvents() {
    if (this.destroyed || this.failed) return;
    const v = this.el?.querySelector("video");
    if (!v || v === this.videoEl) return;
    this.videoEl = v;
    this._dbg("video-el-found", { tag: v.tagName, cls: v.className });
    // 用户已经点过「取消静音」就保持放开：组件重建 video 元素会把 muted 带回 true
    if (!this.muted) v.muted = false;
    this._bindTransport();
    if (this.webrtc || this.hasAudio) this._startAudioWatch();

    v.playsInline = true;
    v.setAttribute("webkit-playsinline", "");
    const listen = (event, fn) => {
      const handler = () => {
        if (!this.destroyed && !this.failed && this.videoEl === v) fn();
      };
      v.addEventListener(event, handler);
      this.listeners.push(() => v.removeEventListener(event, handler));
    };
    listen("error", () => {
      this._fail(v.error?.message || "视频解码或加载失败");
    });
    listen("playing", () => this._fireReady());
    listen("timeupdate", () => {
      if (v.currentTime > 0.2) this._fireReady();
    });
    if (v.paused) this.play();
  }

  /**
   * 周期巡检：重新定位 video 元素并按需重绑。
   *
   * Webrtc tech 在初始化失败/重连时会整体重建 video，一次性绑定会挂在已移除的
   * 旧节点上，表现为「画面在播、onReady 永远不来」，上层看门狗 12 秒后误报失败。
   * 顺带用 currentTime > 0.2 兜住不发 playing 的通路。
   */
  _startReadyWatchdog() {
    if (this._readyTimer || this.destroyed) return;
    this._readyTimer = setInterval(() => {
      if (this.destroyed) {
        this._stopReadyWatchdog();
        return;
      }
      if (this._readyFired) {
        this._stopReadyWatchdog();
        return;
      }
      const v = this.el && this.el.querySelector("video");
      if (!v) return;
      if (v !== this.videoEl) this._bindVideoEvents();
      this._bindTransport();
      if (v.currentTime > 0.2) this._fireReady();
    }, 500);
  }

  /** 停止就绪巡检。 */
  _stopReadyWatchdog() {
    this._observer?.disconnect();
    this._observer = null;
    if (this._readyTimer) {
      clearInterval(this._readyTimer);
      this._readyTimer = null;
    }
  }

  /**
   * 当前媒体是否带音轨。
   *
   * WebRTC 直接看 MediaStream：ZLM 在源流没有音频帧时会把 answer 里的 audio 段
   * 标成 `a=inactive`，浏览器根本不建轨（`getAudioTracks()` 为空），
   * 此时再点「取消静音」也没用 —— 界面要如实告诉用户「该通道无音频」。
   * FLV/MSE 没有等价接口，只能看解码字节数（Chromium 的
   * `webkitAudioDecodedByteCount` 在出过音频帧后才大于 0）。
   *
   * @returns {boolean} 是否检测到音轨
   */
  hasAudioTrack() {
    const v = this.videoEl;
    if (!v) return false;
    if (v.srcObject && typeof v.srcObject.getAudioTracks === "function") {
      return v.srcObject.getAudioTracks().length > 0;
    }
    if (typeof v.webkitAudioDecodedByteCount === "number") {
      return v.webkitAudioDecodedByteCount > 0;
    }
    if (typeof v.mozHasAudio === "boolean") {
      return v.mozHasAudio;
    }
    // Safari 等没有探测手段：按「有音频」处理，避免误报无音轨
    return true;
  }

  /**
   * 起播后一段时间内轮询音轨：WebRTC 的轨由 ontrack 异步加入，
   * 起播瞬间判一次必然误报「无音频」。
   *
   * @private
   */
  _startAudioWatch() {
    if (this._audioTimer || this.destroyed) return;
    let ticks = 0;
    const tick = () => {
      if (this.destroyed) {
        this._stopAudioWatch();
        return;
      }
      ticks += 1;
      // 还没出画面就先别下结论：WebRTC 的 track 是 ontrack 异步塞进来的
      if (!this.videoEl || (!this._readyFired && this.currentTime() < 0.2)) {
        if (ticks > 120) this._stopAudioWatch();
        return;
      }
      const has = this.hasAudioTrack();
      if (has !== this._audioKnown) {
        this._audioKnown = has;
        this.onAudioChange(has);
      }
      // 有音频就不用再测；没有的多测 30 秒（部分设备音轨要等几个 GOP 才出数据）
      if (has || ticks > 60) this._stopAudioWatch();
    };
    this._audioTimer = setInterval(tick, 500);
  }

  /** @private */
  _stopAudioWatch() {
    if (this._audioTimer) {
      clearInterval(this._audioTimer);
      this._audioTimer = null;
    }
  }

  /** 统一错误处理。 */
  _onErrorEvent(e) {
    if (this.destroyed || this.failed) return;
    const code =
      e && (e.code !== undefined ? e.code : e.detail && e.detail.code);
    const msg =
      (e && (e.message || e.msg)) ||
      (e && e.detail && (e.detail.message || e.detail.msg)) ||
      "";
    /*
     * 只把「带具体信息的错误」当作致命错误。
     *
     * <p>组件的 error 事件有时只传一个裸 Event（无 code / message），
     * 实测在正常起播过程中也会发一次；据此判定失败会白白多付一次起播延迟。
     * 真正的判据由底层 video 的 error 与上层超时看门狗负责。
     */
    if (!code && !msg) {
      this.lastNotice = this.lastNotice || "无信息的 error 事件（已忽略）";
      this._dbg("component-error-bare", {});
      return;
    }
    this._dbg("component-error", { code, msg: String(msg).slice(0, 100) });
    this._fail(String(msg || "播放失败，错误码 " + code).slice(0, 120));
  }

  _fireReady() {
    if (
      this._readyFired ||
      this.destroyed ||
      this.failed ||
      !this.videoEl?.videoWidth ||
      this.videoEl.paused
    )
      return;
    this._readyFired = true;
    if (!this.webrtc && !this.hasAudio) this.onAudioChange(false);
    this._stopReadyWatchdog();
    this.onReady();
  }

  _fail(msg) {
    if (this.failed || this.destroyed) return;
    this.failed = true;
    this.lastError = { message: msg };
    this._dbg("fail", { msg });
    this.onError(msg);
  }

  /** 当前播放位置（秒）。 */
  currentTime() {
    return this.videoEl ? this.videoEl.currentTime : 0;
  }

  /**
   * 取 video.js Player 实例（回放要把 seeking/pause/play 转成 SIP 指令）。
   *
   * videojs.players 的键是 Player id，video 元素 id 是 tech id，
   * 直接用 videoEl.id 会拿到只有 on 的 Component，故走 .video-js 根元素 id。
   *
   * @returns {object|null}
   */
  vjsPlayer() {
    if (!this.videoEl) return null;
    const vjs = typeof window !== "undefined" ? window.videojs : null;
    if (!vjs) return null;
    // Player 的根元素包着 tech 元素，从它拿 id 最准
    const root = this.videoEl.closest
      ? this.videoEl.closest(".video-js")
      : null;
    if (root && root.id) {
      try {
        const p =
          typeof vjs.getPlayer === "function" ? vjs.getPlayer(root.id) : null;
        if (p && typeof p.on === "function") return p;
      } catch {
        // 忽略：换下一条路径
      }
    }
    // 兜底：遍历注册表，找 tech 元素就是当前 video 的那个
    try {
      const reg = vjs.players || {};
      for (const k of Object.keys(reg)) {
        const p = reg[k];
        const el =
          p && p.tech_ && typeof p.tech_.el === "function"
            ? p.tech_.el()
            : null;
        if (el === this.videoEl) return p;
      }
    } catch {
      // 忽略
    }
    return null;
  }

  /**
   * 订阅播放器事件：优先用 video.js 实例，拿不到时退回 video 元素原生事件。
   *
   * @param {string} event 事件名
   * @param {Function} handler 回调
   * @returns {Function} 取消订阅
   */
  on(event, handler) {
    const p = this.vjsPlayer();
    if (p && typeof p.on === "function") {
      p.on(event, handler);
      return () => {
        try {
          p.off(event, handler);
        } catch {
          // 忽略
        }
      };
    }

    const media = this.videoEl;
    if (!media) return () => {};
    media.addEventListener(event, handler);
    return () => media.removeEventListener(event, handler);
  }

  play() {
    const video = this.videoEl;
    if (!video) return;
    video.play()?.catch(error => {
      if (
        this.destroyed ||
        this.failed ||
        this.videoEl !== video ||
        this._readyFired
      )
        return;
      if (error.name === "NotAllowedError") this.onBlocked?.();
      else if (error.name !== "AbortError" && video.currentSrc)
        this._fail(error.message);
    });
  }

  setMuted(m) {
    this.muted = !!m;
    /*
     * 优先走 video.js 的 API：直接改 video 元素的 muted 不会同步控制栏图标，
     * 会出现「已经出声了、喇叭图标还是静音」的错觉。
     */
    const p = this.vjsPlayer();
    if (p && typeof p.muted === "function") {
      try {
        p.muted(!!m);
      } catch {
        // 忽略：退到底层元素
      }
    }
    if (this.videoEl) {
      this.videoEl.muted = !!m;
      if (!m && this.videoEl.volume === 0) this.videoEl.volume = 1;
    }
  }

  destroy() {
    if (this.destroyed) return;
    this.destroyed = true;
    this._stopReadyWatchdog();
    this._stopAudioWatch();
    this._transport = null;
    for (const off of this.listeners.splice(0)) {
      try {
        off();
      } catch {
        /* tech 可能已由 video.js 释放 */
      }
    }
    const video = this.videoEl;
    const tracks = video?.srcObject?.getTracks?.() || [];
    if (this.vnode) {
      try {
        // render(null, el) 触发 unmounted，组件内部会 destroy videojs 实例
        vueRender(null, this.el);
      } catch {
        // 忽略
      }
      this.vnode = null;
    }

    for (const track of tracks) track.stop();
    if (video) {
      video.pause();
      video.srcObject = null;
      video.removeAttribute("src");
      video.load();
    }
    try {
      // 兜底：清掉可能残留的 video.js 节点
      if (this.el) this.el.innerHTML = "";
    } catch {
      // 忽略
    }
    this.videoEl = null;
  }
}
