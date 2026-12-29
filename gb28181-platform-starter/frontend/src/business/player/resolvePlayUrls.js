/**
 * 从后端返回的流信息构造浏览器可用的播放地址。
 *
 * 后端按设备可达地址（gb28181.media-ip）拼地址，浏览器侧主机名可能不同：
 * 开发模式统一走 vite 代理的同源相对路径；生产模式替换为当前页面主机。
 * HTTPS 页面必须转同源路径，否则 ws/http 会被当混合内容拦掉。
 * RTSP/RTMP 保持原样（只给 VLC/ffplay）。
 *
 * @param {object} streamInfo 后端 play 接口返回的流信息
 * @param {number} [mediaHttpPort] 媒体 HTTP 端口（后端地址缺失时兜底拼 ws-flv）
 * @returns {object} `{ wsFlv, httpFlv, webrtc, hls, rtsp, rtmp }`
 */
export function resolvePlayUrls(streamInfo, mediaHttpPort) {
  if (!streamInfo) return {};
  const out = {
    wsFlv: streamInfo.wsFlv,
    httpFlv: streamInfo.flv || streamInfo.httpFlv,
    webrtc: streamInfo.webrtc,
    hls: streamInfo.hls,
    rtsp: streamInfo.rtsp,
    rtmp: streamInfo.rtmp
  };

  if (
    !out.wsFlv &&
    !out.httpFlv &&
    !out.hls &&
    !out.webrtc &&
    mediaHttpPort &&
    streamInfo.deviceId &&
    streamInfo.channelId
  ) {
    const name = encodeURIComponent(
      streamInfo.deviceId + "_" + streamInfo.channelId
    );
    out.wsFlv =
      "ws://" +
      location.hostname +
      ":" +
      mediaHttpPort +
      "/rtp/" +
      name +
      ".live.flv";
  }

  const proxy = import.meta.env?.DEV || location.protocol === "https:";
  out.wsFlv = mediaUrl(out.wsFlv, true, proxy);
  out.httpFlv = mediaUrl(out.httpFlv, false, proxy);
  out.hls = mediaUrl(out.hls, false, proxy);
  return out;
}

/** WS 必须使用绝对地址。保留路径及签名，开发环境与 HTTPS 都走同源反代。 */
function mediaUrl(value, websocket, proxy) {
  if (!value || typeof value !== "string") return null;
  try {
    const url = new URL(value, location.origin);
    const relative = value.startsWith("/");
    if (
      websocket
        ? !relative && !/^wss?:$/.test(url.protocol)
        : !/^https?:$/.test(url.protocol)
    )
      return null;
    const path = url.pathname + url.search;
    if (proxy || relative) {
      if (!websocket) return path;
      const scheme = location.protocol === "https:" ? "wss://" : "ws://";
      return scheme + location.host + path;
    }
    url.hostname = location.hostname;
    return url.toString();
  } catch {
    return null;
  }
}

export const LIVE_DEFAULT_PROTOCOL = "webrtc";

// 列表顺序即默认回退顺序。协议可用不代表浏览器能解码这一路的音视频。
export const LIVE_PROTOCOLS = [
  { value: "webrtc", label: "WebRTC" },
  { value: "wsflv", label: "WS-FLV" },
  { value: "httpflv", label: "FLV" },
  { value: "hls", label: "HLS" }
];

export function addressFor(proto, urls) {
  switch (proto) {
    case "webrtc":
      return urls?.webrtc;
    case "wsflv":
      return urls?.wsFlv;
    case "httpflv":
      return urls?.httpFlv;
    case "hls":
      return urls?.hls;
    case "mp4":
      return urls?.mp4;
    default:
      return null;
  }
}

export function playbackCandidates(
  urls,
  preferred,
  supported = availableProtocols()
) {
  const choices = supported.filter(({ value }) => !!addressFor(value, urls));
  const first = choices.findIndex(({ value }) => value === preferred);
  if (first > 0) choices.unshift(...choices.splice(first, 1));
  return choices;
}

function supportsAvcMse() {
  if (typeof window === "undefined") return false;
  const MS = window.MediaSource || window.WebKitMediaSource;
  if (!MS || typeof MS.isTypeSupported !== "function") return false;
  try {
    // 用 H.264 baseline 探针（ZLM 默认转出）；HEVC 会误判能放 H.264 的设备
    return MS.isTypeSupported('video/mp4; codecs="avc1.42E01E"');
  } catch {
    // 探针报错：保守当不支持，FLV 走不通还有 WebRTC 兜着
    return false;
  }
}

// flv.js 自管 SourceBuffer，在移动 WebKit 的托管缓冲上不可靠。
export function supportsFlv() {
  return !isAppleWebkit() && supportsAvcMse();
}

export function supportsNativeHls() {
  try {
    const video = document.createElement("video");
    return ["application/vnd.apple.mpegurl", "application/x-mpegURL"].some(
      type => ["maybe", "probably"].includes(video.canPlayType(type))
    );
  } catch {
    return false;
  }
}

export function supportsHls() {
  return supportsNativeHls() || supportsAvcMse();
}

export function isAppleWebkit() {
  if (typeof navigator === "undefined") return false;
  const ua = navigator.userAgent || "";
  if (/iPad|iPhone|iPod/.test(ua)) return true;
  if (navigator.platform === "MacIntel" && (navigator.maxTouchPoints || 0) > 1)
    return true;
  // macOS 上的 Safari：vendor 是 Apple，且不是 Chromium 换皮
  const vendor = navigator.vendor || "";
  return (
    vendor === "Apple Computer, Inc." &&
    !/Chrome|Chromium|Edg|OPR|Electron/.test(ua)
  );
}

/** 能否播放 WebRTC：判据与 tech 自己的 isSupported 一致（RTCPeerConnection 存在）。 */
export function supportsWebrtc() {
  return (
    typeof window !== "undefined" &&
    typeof window.RTCPeerConnection === "function"
  );
}

export function availableProtocols() {
  const flv = supportsFlv();
  const support = {
    webrtc: supportsWebrtc(),
    wsflv: flv && typeof window.WebSocket === "function",
    httpflv: flv,
    hls: supportsHls()
  };
  return LIVE_PROTOCOLS.filter(({ value }) => support[value]);
}

/** 平台文件接口需要登录态。对象存储的签名地址原样传给 video。 */
export function recordSource(record, token, origin) {
  if (!record) return "";
  const base = "/api/v1/cloudrecord/file/";
  const url =
    record.playUrl ||
    (record.recordId ? base + encodeURIComponent(record.recordId) : "");
  if (!url || !token) return url;
  try {
    const parsed = new URL(url, origin);
    if (
      parsed.origin !== origin ||
      !parsed.pathname.startsWith(base) ||
      parsed.search
    )
      return url;
    parsed.searchParams.set("Authorization", token);
    return parsed.href;
  } catch {
    return "";
  }
}
