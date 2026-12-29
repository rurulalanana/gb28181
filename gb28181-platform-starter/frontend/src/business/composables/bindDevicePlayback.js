/**
 * 设备录像由 SIP 控制推流，浏览器的速率和 seek 不能直接作用于设备。
 * 只转发用户输入，避免把缓冲恢复或 HLS 内部定位解释为设备命令。
 */
export function bindDevicePlayback(engine, vod, position) {
  const media = engine.videoEl;
  const host = engine.el;
  const unsubs = [];
  let last = null;
  let userActionAt = 0;
  let suppressUntil = 0;
  const markInput = () => {
    userActionAt = Date.now();
  };
  const userInput = () => Date.now() - userActionAt < 600;
  for (const event of [
    "pointerdown",
    "pointerup",
    "touchend",
    "keydown",
    "click"
  ]) {
    host.addEventListener(event, markInput, true);
    unsubs.push(() => host.removeEventListener(event, markInput, true));
  }
  const sync = () => {
    const now = media.currentTime;
    if (!Number.isFinite(now)) return;
    if (last !== null && Math.abs(now - last) > 3) vod.onJump?.(now - last);
    last = now;
    position.value = now;
  };
  unsubs.push(engine.on("timeupdate", sync));
  // 部分 WebRTC tech 不转发 timeupdate。只为设备录像补轮询。
  if (engine.webrtc) {
    const timer = setInterval(sync, 500);
    unsubs.push(() => clearInterval(timer));
  }
  unsubs.push(
    engine.on("seeking", () => {
      if (!userInput() || Date.now() < suppressUntil || engine.hls) return;
      vod.onSeek?.(Math.max(0, Math.min(vod.duration, media.currentTime)));
    })
  );
  unsubs.push(
    engine.on("pause", () => {
      if (userInput() && !media.ended) vod.onPause?.();
    })
  );
  unsubs.push(
    engine.on("play", () => {
      if (userInput()) vod.onResume?.();
    })
  );
  unsubs.push(
    engine.on("ratechange", () => {
      const rate = media.playbackRate;
      if (!Number.isFinite(rate) || rate === 1) return;
      media.playbackRate = 1;
      if (userInput()) vod.onRate?.(rate);
    })
  );
  // 设备定位可能在 MSE 中留下缓冲空洞，跳到下一段时避免再次发起 SIP 定位。
  function skipGap() {
    if (media.paused || media.seeking || media.readyState >= 3) return;
    const ranges = media.buffered;
    for (let i = 0; i < ranges.length; i++) {
      if (media.currentTime + 0.4 < ranges.start(i)) {
        suppressUntil = Date.now() + 300;
        media.currentTime = ranges.start(i) + 0.05;
        return;
      }
      if (media.currentTime + 0.05 < ranges.end(i)) return;
    }
  }
  if (!engine.webrtc && !engine.hls) {
    const timer = setInterval(skipGap, 500);
    unsubs.push(() => clearInterval(timer), engine.on("waiting", skipGap));
  }
  return () => unsubs.forEach(off => off());
}
