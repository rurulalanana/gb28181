<template>
  <div class="media-player">
    <div ref="surface" class="media-surface" />
    <button
      v-if="needsGesture"
      class="media-resume"
      type="button"
      @click.stop="resume"
    >
      点击播放
    </button>
    <Teleport :to="target || 'body'" :disabled="!target">
      <div
        v-if="showProtocol || qualityOptions.length"
        ref="tools"
        class="media-tools"
        @click.stop
        @dblclick.stop
      >
        <select
          v-if="showProtocol"
          aria-label="播放协议"
          :value="protocol"
          @change="switchProtocol($event.target.value)"
        >
          <option
            v-for="option in choices"
            :key="option.value"
            :value="option.value"
          >
            {{ option.label }}
          </option>
        </select>
        <select
          v-if="qualityOptions.length"
          aria-label="码流"
          :value="quality"
          @change="emit('quality-change', $event.target.value)"
        >
          <option
            v-for="option in qualityOptions"
            :key="option.value"
            :value="option.value"
          >
            {{ option.label }}
          </option>
        </select>
      </div>
    </Teleport>
  </div>
</template>

<script setup>
import {
  computed,
  onBeforeUnmount,
  onDeactivated,
  onMounted,
  ref,
  watch
} from "vue";
import { streamApi, systemApi } from "@biz/api";
import { useFullscreenOverlay } from "@biz/composables/useFullscreenOverlay";
import { readToken } from "@biz/api/http";
import { useLivePlayer } from "@biz/composables/useLivePlayer";
import { useStreamPlayback } from "@biz/composables/useStreamPlayback";
import { resolvePlayUrls, recordSource } from "@biz/player/resolvePlayUrls";

const props = defineProps({
  record: { type: Object, default: null },
  protocolMenu: Boolean,
  qualityOptions: { type: Array, default: () => [] },
  quality: { type: String, default: "auto" }
});
const emit = defineEmits([
  "status",
  "protocol-change",
  "quality-change",
  "ended",
  "fatal"
]);
const tools = ref(null);
const { target } = props.protocolMenu
  ? useFullscreenOverlay(tools)
  : { target: null };
const surface = ref(null);
const session = useLivePlayer(surface, {
  onFatal: msg => emit("fatal", msg),
  onEnded: () => emit("ended"),
  onProtocol: (value, wanted) => emit("protocol-change", value, wanted)
});
const {
  state,
  playing,
  protocol,
  choices,
  position,
  hasAudio,
  needsGesture,
  resume,
  setMuted
} = session;
const showProtocol = computed(
  () => props.protocolMenu && choices.value.length > 1
);
watch([state, playing], ([status, active]) => emit("status", status, active));

let channel = null;
const recovery = useStreamPlayback({
  stopSession: () =>
    streamApi.stop({
      serial: channel.source.serial,
      code: channel.source.code
    }),
  replay: () => startChannel(channel),
  onRebuilding: () => {
    state.value = "重新拉流中…";
  },
  onExhausted: () => emit("fatal", state.value)
});

function stop() {
  channel?.controller.abort();
  channel = null;
  recovery.reset();
  session.stop();
}

function startStream(streamId, info, options) {
  const urls = resolvePlayUrls(info, options.mediaHttpPort);
  // 公开直播接口只返回设备与通道标识，协商走平台同源接口。
  if (!streamId) urls.webrtc = null;
  else if (options.allowRtc) urls.webrtc = streamId;
  return session.play(streamId, urls, options);
}

function playStream(streamId, info, options = {}) {
  stop();
  return startStream(streamId, info, options);
}

/** 持有本次请求的对象作为标识，旧设备的迟到响应不能接管同一个格子。 */
async function startChannel(request) {
  const { source, options, controller } = request;
  const streamId = source.serial + "/" + source.code;
  state.value = "点播中…";
  let info;
  try {
    try {
      info = await streamApi.start(source, controller.signal);
    } catch (error) {
      // 明确指定了码流时，复用旧流会让主/子码流标签与画面不符。
      if (request !== channel || source.streamnumber != null) throw error;
      info = await streamApi.info(streamId, true, controller.signal);
    }
  } catch (error) {
    if (request !== channel) return false;
    state.value = "点播失败";
    emit("fatal", error.message || state.value);
    return false;
  }
  if (request !== channel) return false;
  // 仅旧版直播接口可能缺少全部地址。不要让正常起播等待额外的系统信息请求。
  if (
    info?.deviceId &&
    info.channelId &&
    !info.flv &&
    !info.httpFlv &&
    !info.hls &&
    !info.webrtc &&
    !info.wsFlv
  ) {
    const server = await systemApi.serverinfo().catch(() => null);
    if (request !== channel) return false;
    options.mediaHttpPort = server?.mediaHttp;
  }
  options.onStarted?.(info?.streamId || streamId);
  return startStream(info?.streamId || streamId, info, {
    ...options,
    onStall: () => recovery.handleStall(),
    onStable: () => recovery.refund()
  });
}

function playChannel(source, options = {}) {
  stop();
  channel = {
    source: { ...source },
    options: { ...options },
    controller: new AbortController()
  };
  return startChannel(channel);
}

function switchProtocol(value) {
  recovery.reset();
  if (channel) channel.options.proto = value;
  return session.switchProtocol(value);
}

function playRecord(record) {
  stop();
  if (record)
    session.play("", {
      mp4: recordSource(record, readToken(), location.origin)
    });
}

onMounted(() => {
  if (props.record) playRecord(props.record);
});
watch(() => props.record, playRecord, { flush: "post" });
onBeforeUnmount(stop);
onDeactivated(stop);

defineExpose({
  playStream,
  playChannel,
  switchProtocol,
  stop,
  setMuted,
  playing,
  state,
  protocol,
  position,
  hasAudio,
  needsGesture
});
</script>

<style scoped>
.media-player,
.media-surface {
  position: absolute;
  inset: 0;
}

.media-resume,
.media-tools {
  position: absolute;
  z-index: 8;
}

.media-resume {
  top: 50%;
  left: 50%;
  padding: 10px 20px;
  color: white;
  cursor: pointer;
  background: rgb(0 0 0 / 80%);
  border: 1px solid currentcolor;
  border-radius: 6px;
  transform: translate(-50%, -50%);
}

.media-tools {
  right: 8px;
  bottom: 48px;
  display: flex;
  gap: 6px;
}

.media-tools select {
  height: 32px;
  padding: 0 6px;
  font-size: 13px;
  color: white;
  cursor: pointer;
  background: rgb(10 15 24 / 80%);
  border: 1px solid rgb(255 255 255 / 32%);
  border-radius: 4px;
}

@media (hover: hover) {
  .media-player:not(:hover, :focus-within) .media-tools {
    pointer-events: none;
    opacity: 0;
  }
}
</style>
