import test from "node:test";
import assert from "node:assert/strict";
import {
  addressFor,
  availableProtocols,
  playbackCandidates,
  recordSource,
  resolvePlayUrls,
  LIVE_PROTOCOLS
} from "../src/business/player/resolvePlayUrls.js";
import { useStreamPlayback } from "../src/business/composables/useStreamPlayback.js";
import { bindDevicePlayback } from "../src/business/composables/bindDevicePlayback.js";

const order = (urls, preferred, supported = LIVE_PROTOCOLS) =>
  playbackCandidates(urls, preferred, supported).map(x => x.value);
const site = "https://camera.example:8443";

test("首选项排第一，失败后其余可用协议各尝试一次", () => {
  const urls = { wsFlv: "ws", httpFlv: "flv", webrtc: "rtc", hls: "hls" };
  assert.deepEqual(order(urls, "httpflv"), [
    "httpflv",
    "webrtc",
    "wsflv",
    "hls"
  ]);
  assert.deepEqual(order(urls, "invalid"), [
    "webrtc",
    "wsflv",
    "httpflv",
    "hls"
  ]);
  assert.equal(addressFor("unknown", urls), null);
});

test("地址和浏览器能力取交集，不能把 HTTP-FLV 当成 WS-FLV", () => {
  assert.deepEqual(order({ httpFlv: "flv" }, "wsflv"), ["httpflv"]);
  assert.deepEqual(order({ wsFlv: "ws" }, "httpflv"), ["wsflv"]);
  assert.deepEqual(
    order({ hls: "hls", webrtc: "rtc" }, "webrtc", [{ value: "hls" }]),
    ["hls"]
  );
  assert.deepEqual(order({ webrtc: "rtc" }, "webrtc", []), []);
  assert.deepEqual(order({ rtsp: "rtsp" }), []);
});

test("原生 HLS、MSE、无 WebSocket 以及无法解码 AVC 的浏览器", t => {
  globalThis.window = {};
  globalThis.document = {
    createElement: () => ({ canPlayType: () => "maybe" })
  };
  t.after(() => {
    delete globalThis.window;
    delete globalThis.document;
  });
  const supported = () => availableProtocols().map(item => item.value);
  assert.deepEqual(supported(), ["hls"]);
  globalThis.document.createElement = () => ({ canPlayType: () => "" });
  window.MediaSource = { isTypeSupported: () => true };
  assert.deepEqual(supported(), ["httpflv", "hls"]);
  window.MediaSource.isTypeSupported = () => false;
  assert.deepEqual(supported(), []);
  window.RTCPeerConnection = class {};
  assert.deepEqual(supported(), ["webrtc"]);
});

test("HTTPS 反代保留签名、相对路径和端口，HTTP 直连保留媒体端口", t => {
  globalThis.location = new URL(site);
  t.after(() => {
    delete globalThis.location;
  });
  const info = {
    wsFlv: "ws://internal:8081/a/b.live.flv?t=a%2Fb",
    flv: "http://internal:8081/a/b.live.flv",
    hls: "http://internal:8081/a/b/hls.m3u8?e=123"
  };
  const urls = resolvePlayUrls(info);
  assert.equal(urls.wsFlv, "wss://camera.example:8443/a/b.live.flv?t=a%2Fb");
  assert.equal(urls.httpFlv, "/a/b.live.flv");
  assert.equal(urls.hls, "/a/b/hls.m3u8?e=123");
  assert.equal(
    resolvePlayUrls({ wsFlv: "/rtp/1.live.flv" }).wsFlv,
    "wss://camera.example:8443/rtp/1.live.flv"
  );
  globalThis.location = new URL("http://camera.example");
  assert.equal(
    resolvePlayUrls(info).httpFlv,
    "http://camera.example:8081/a/b.live.flv"
  );
  assert.equal(
    resolvePlayUrls(
      { hls: "/a/b/hls.m3u8", deviceId: "a", channelId: "b" },
      8081
    ).wsFlv,
    null
  );
  assert.equal(
    resolvePlayUrls({ flv: "data:text/plain,invalid" }).httpFlv,
    null
  );
});

test("只给本地录像文件接口加凭证，签名地址不重写", () => {
  const token = "test/value+123";
  const file = "/api/v1/cloudrecord/file/";
  const actual = new URL(recordSource({ recordId: "a/b" }, token, site));
  assert.equal(actual.pathname, file + "a%2Fb");
  assert.equal(actual.searchParams.get("Authorization"), token);
  for (const url of [
    "/record/a.mp4?e=1&t=a%2Fb",
    "https://objects.example/file?signature=s",
    "https://objects.example" + file + "id",
    file + "id?sig=123"
  ]) {
    assert.equal(recordSource({ playUrl: url }, token, site), url);
  }
  assert.equal(recordSource({}, token, site), "");
});

test("关闭或切流时取消等待 stop 的自动重建", async () => {
  let finish;
  let starts = 0;
  const recovery = useStreamPlayback({
    stopSession: () =>
      new Promise(r => {
        finish = r;
      }),
    replay: () => starts++
  });
  const pending = recovery.handleStall();
  recovery.reset();
  finish();
  assert.equal(await pending, false);
  assert.equal(starts, 0);
});

test("不同格子的重建次数互不影响，稳定后恢复预算", async () => {
  let started = 0;
  const make = () => useStreamPlayback({ replay: () => started++ });
  const a = make(),
    b = make();
  assert.equal(await a.handleStall(), true);
  assert.equal(await a.handleStall(), true);
  assert.equal(await a.handleStall(), false);
  assert.equal(await b.handleStall(), true);
  a.refund();
  assert.equal(await a.handleStall(), true);
  assert.equal(started, 4);
});

test("设备回放只转发用户指令，释放后不再触发 SIP 或进度更新", () => {
  const video = Object.assign(new EventTarget(), {
    currentTime: 0,
    playbackRate: 1
  });
  const host = new EventTarget();
  const engine = {
    el: host,
    videoEl: video,
    on: (type, fn) => {
      video.addEventListener(type, fn);
      return () => video.removeEventListener(type, fn);
    }
  };
  const events = [];
  const pos = { value: 0 };
  const off = bindDevicePlayback(
    engine,
    {
      duration: 60,
      onPause: () => events.push("pause"),
      onResume: () => events.push("resume"),
      onRate: r => events.push(r),
      onSeek: t => events.push(t)
    },
    pos
  );
  try {
    video.dispatchEvent(new Event("pause"));
    host.dispatchEvent(new Event("click"));
    video.currentTime = 12;
    video.playbackRate = 2;
    for (const event of [
      "pause",
      "play",
      "ratechange",
      "seeking",
      "timeupdate"
    ])
      video.dispatchEvent(new Event(event));
    assert.equal(video.playbackRate, 1);
    assert.equal(pos.value, 12);
  } finally {
    off();
  }
  video.currentTime = 42;
  video.dispatchEvent(new Event("pause"));
  video.dispatchEvent(new Event("timeupdate"));
  assert.deepEqual(events, ["pause", "resume", 2, 12]);
  assert.equal(pos.value, 12);
});
