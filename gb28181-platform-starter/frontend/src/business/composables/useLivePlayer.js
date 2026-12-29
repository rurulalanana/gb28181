import { ref, shallowRef } from "vue";
import { log } from "@biz/player/FlvDiag";
import { LivePlayerEngine } from "@biz/player/LivePlayerEngine";
import { NativeVideoEngine } from "@biz/player/NativeVideoEngine";
import {
  addressFor,
  playbackCandidates,
  LIVE_DEFAULT_PROTOCOL
} from "@biz/player/resolvePlayUrls";
import { bindDevicePlayback } from "./bindDevicePlayback";

const startupTimeout = 12000;
const stableTime = 10000;

function webrtcUrlOf(streamId) {
  if (typeof window === "undefined" || !streamId) return "";
  const scheme = window.location.protocol === "https:" ? "webrtcs" : "webrtc";
  const peerId = "lp-" + Math.random().toString(36).slice(2, 10);
  return (
    `${scheme}://${window.location.host}/api/v1/webrtc/srs` +
    `?stream=${encodeURIComponent(streamId)}&peerId=${encodeURIComponent(peerId)}`
  );
}

function createEngine(proto, config) {
  if (proto === "mp4" || proto === "hls") {
    return new NativeVideoEngine({ ...config, hls: proto === "hls" });
  }
  return new LivePlayerEngine({
    ...config,
    webrtc: proto === "webrtc",
    hideProgress: true
  });
}

/**
 * 只允许当前会话的当前引擎更新 UI。切流、关闭或卸载均立即结束等待中的 play。
 * 起播失败按实际地址逐个回退，全部尝试结束后才让业务层决定是否重建设备会话。
 */
export function useLivePlayer(container, hooks = {}) {
  const state = ref("未开始");
  const playing = ref(false);
  const protocol = ref("");
  const choices = shallowRef([]);
  const hasAudio = ref(null);
  const needsGesture = ref(false);
  const position = ref(0);
  let current = null;

  function release(session) {
    const attempt = session?.attempt;
    if (attempt) {
      session.attempt = null;
      clearTimeout(attempt.timeout);
      clearTimeout(attempt.stable);
      attempt.off?.();
      attempt.offReplay?.();
      attempt.unbind?.();
      try {
        attempt.engine.destroy();
      } catch {
        log("err", { stage: "destroy", proto: protocol.value });
      } finally {
        attempt.host.remove();
      }
    }
    playing.value = false;
    needsGesture.value = false;
    hasAudio.value = null;
  }

  function stop() {
    const previous = current;
    current = null;
    release(previous);
    position.value = 0;
    previous?.resolve(false);
    choices.value = [];
    protocol.value = "";
    state.value = "已停止";
  }

  function attemptNext(session) {
    const { urls, opts, streamId, pending } = session;
    release(session);
    if (!pending.length || !container.value) {
      const message = session.error || "没有当前浏览器可用的播放地址";
      state.value = "播放失败：" + message;
      session.resolve(false);
      if (session.timeout && opts.onStall) opts.onStall(message);
      else hooks.onFatal?.(message);
      return;
    }

    const proto = pending.shift();
    position.value = 0;
    protocol.value = proto;
    state.value = proto === "webrtc" ? "协商中…" : "加载中…";
    // 每次尝试有独立挂载点，异步返回的旧引擎不能移除新画面。
    const host = document.createElement("div");
    host.style.cssText = "position:relative;width:100%;height:100%";
    container.value.appendChild(host);
    const attempt = { host, ready: false };
    session.attempt = attempt;
    const active = () => current === session && session.attempt === attempt;
    const fail = message => {
      if (!active() || attempt.failed) return;
      attempt.failed = true;
      session.error = message;
      log("err", { stage: "playback-failed", proto });
      // 避开在底层播放器事件分发或组件渲染过程中同步销毁实例。
      queueMicrotask(() => {
        if (active()) attemptNext(session);
      });
    };
    attempt.arm = () => {
      clearTimeout(attempt.timeout);
      attempt.timeout = setTimeout(() => {
        session.timeout = true;
        fail("等待视频画面超时");
      }, startupTimeout);
    };
    const engine = createEngine(proto, {
      el: host,
      onDebug: stage => log("lp", { stage, proto }),
      url: proto === "webrtc" ? webrtcUrlOf(streamId) : addressFor(proto, urls),
      onAudioChange: has => {
        if (!active()) return;
        hasAudio.value = has;
        // 电视墙按当前可见格子数统一控制音量。无用户交互时保持静音以符合自动播放策略。
        if (
          has &&
          !opts.managedAudio &&
          navigator.userActivation?.hasBeenActive
        )
          engine.setMuted(false);
      },
      onBlocked() {
        if (!active() || attempt.ready) return;
        clearTimeout(attempt.timeout);
        needsGesture.value = true;
        state.value = "请点击播放";
      },
      onReady() {
        if (!active() || attempt.ready || attempt.failed) return;
        attempt.ready = true;
        log("lp", { stage: "ready", proto });
        clearTimeout(attempt.timeout);
        session.timeout = false;
        needsGesture.value = false;
        playing.value = true;
        state.value = "播放中";
        if (opts.vod)
          attempt.unbind = bindDevicePlayback(engine, opts.vod, position);
        attempt.offReplay = engine.on("playing", () => {
          if (!active() || playing.value) return;
          playing.value = true;
          state.value = "播放中";
        });
        attempt.off = engine.on("ended", () => {
          if (!active()) return;
          clearTimeout(attempt.stable);
          playing.value = false;
          state.value = "播放结束";
          hooks.onEnded?.();
        });
        if (opts.onStable)
          attempt.stable = setTimeout(() => {
            if (active() && playing.value) opts.onStable();
          }, stableTime);
        session.resolve(true);
        hooks.onProtocol?.(proto, opts.proto);
      },
      onError: fail
    });
    attempt.engine = engine;
    attempt.arm();
    engine
      .start()
      .then(ok => {
        if (ok === false) fail("播放器初始化失败");
      })
      .catch(error => fail(error.message || "播放器初始化失败"));
  }

  function play(streamId, urls, opts = {}) {
    stop();
    if (urls.mp4) choices.value = [{ value: "mp4", label: "MP4" }];
    else
      choices.value = playbackCandidates(
        urls,
        opts.proto || LIVE_DEFAULT_PROTOCOL
      );
    return new Promise(resolve => {
      current = {
        streamId,
        urls,
        opts,
        resolve,
        pending: choices.value.map(item => item.value)
      };
      attemptNext(current);
    });
  }

  function switchProtocol(proto) {
    if (!current || current.urls.mp4 || !proto) return false;
    if (playing.value && proto === protocol.value) return true;
    return play(current.streamId, current.urls, { ...current.opts, proto });
  }

  function resume() {
    const attempt = current?.attempt;
    if (!attempt || !needsGesture.value) return;
    needsGesture.value = false;
    state.value = "加载中…";
    attempt.arm();
    attempt.engine.play();
  }

  function setMuted(muted) {
    current?.attempt?.engine.setMuted(muted);
  }

  return {
    state,
    playing,
    position,
    hasAudio,
    protocol,
    choices,
    needsGesture,
    play,
    stop,
    setMuted,
    resume,
    switchProtocol
  };
}
