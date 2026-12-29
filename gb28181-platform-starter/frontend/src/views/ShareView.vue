<template>
  <div class="share-page">
    <div class="share-card">
      <div class="share-head">
        <h2 class="share-title">{{ info?.name || "录像分享" }}</h2>
        <div v-if="info" class="share-meta">
          <span>开始：{{ fmtTs(info.startAt) }}</span>
          <span>时长：{{ info.duration ?? "—" }} 秒</span>
        </div>
      </div>

      <div v-loading="loading" class="share-body">
        <el-alert
          v-if="error"
          :title="error"
          type="error"
          show-icon
          :closable="false"
        />
        <div v-else class="video-box">
          <MediaPlayer ref="player" class="video-container" protocol-menu />
        </div>
      </div>

      <div v-if="!error" class="share-foot">
        <el-tag :type="playStateType" size="small">{{ playState }}</el-tag>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, ref, watch } from "vue";
import { useRoute } from "vue-router";
import MediaPlayer from "@biz/components/MediaPlayer.vue";
import { usePlayerStateType } from "@biz/composables/usePlayerState";

const route = useRoute();

const info = ref(null);
const loading = ref(false);
const error = ref("");
const player = ref(null);
const playState = computed(() => player.value?.state || "未开始");
const playStateType = usePlayerStateType(playState);

function fmtTs(v) {
  if (!v) return "—";
  const t = String(v).trim();
  if (t.length !== 14 || !/^\d{14}$/.test(t)) return t;
  return `${t.slice(0, 4)}-${t.slice(4, 6)}-${t.slice(6, 8)} ${t.slice(8, 10)}:${t.slice(10, 12)}:${t.slice(12, 14)}`;
}

/** 拉取分享信息并起播。 */
async function load(token, _, onCleanup) {
  const request = new AbortController();
  onCleanup(() => request.abort());
  player.value?.stop();
  info.value = null;
  loading.value = true;
  error.value = "";
  try {
    if (!token) {
      throw new Error("分享链接无效");
    }
    const resp = await fetch(
      `/api/v1/cloudrecord/share/${encodeURIComponent(token)}`,
      { signal: request.signal }
    );
    const json = await resp.json();
    if (request.signal.aborted) return;
    if (json.code !== 0) {
      throw new Error(json.msg || "分享链接无效或已过期");
    }
    info.value = json.data;
    const data = json.data;
    const stream =
      data.streamId ||
      data.webrtc?.match(/^webrtcs?:\/\/[^/]+\/([^?#]+)/i)?.[1];
    loading.value = false;
    await nextTick();
    if (!request.signal.aborted) await player.value?.playStream(stream, data);
  } catch (e) {
    if (!request.signal.aborted) error.value = e.message || "加载失败";
  } finally {
    if (!request.signal.aborted) loading.value = false;
  }
}

watch(() => String(route.params.token || route.query.token || ""), load, {
  immediate: true
});
</script>

<style scoped>
.share-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--bg-app);
  padding: 32px 16px;
}

.share-card {
  width: 100%;
  max-width: 960px;
  background: var(--bg-surface);
  border: 1px solid var(--line);
  border-radius: 8px;
  overflow: hidden;
}

.share-head {
  padding: 16px 20px;
  border-bottom: 1px solid var(--line);
}

.share-title {
  margin: 0 0 4px;
  font-size: 16px;
  font-weight: 600;
  color: var(--text-primary);
}

.share-meta {
  display: flex;
  gap: 16px;
  font-size: 12.5px;
  color: var(--text-secondary);
}

.share-body {
  padding: 16px 20px;
}

.share-foot {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 0 20px 16px;
}
</style>
