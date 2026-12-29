<template>
  <div ref="pageRef" class="page is-fill dash-page">
    <!--
      页头带：左「实时监测 + 最近更新时间」，右「刷新 / 大屏展示」。
      原来这里只有两个按钮贴在最右端，横栏 1300px 全空 —— 视觉上是一条
      无缘无故的横向切缝。左端放上真实的运行状态（数据是不是活的、
      上一次成功刷新是什么时候）之后，这条带子两头顶住，读起来才是「页头」
      而不是「漂在空中的两个按钮」。
    -->
    <header class="dash-head">
      <div class="dash-status">
        <span
          class="status-dot"
          :class="{ 'is-stale': stale }"
          aria-hidden="true"
        />
        <span class="status-text">{{ stale ? "连接中断" : "实时监测" }}</span>
        <span v-if="lastUpdated" class="status-meta"
          >最近更新 {{ lastUpdated }}</span
        >
      </div>
      <div class="dash-actions">
        <el-button size="small" :loading="loading" @click="load(true)">
          <el-icon><Refresh /></el-icon> 刷新
        </el-button>
        <el-button size="small" @click="toggleFullscreen">
          <el-icon><FullScreen /></el-icon> 大屏展示
        </el-button>
      </div>
    </header>

    <!-- 6 卡网格：3 列 × 2 行（通道信息 / 负载 / CPU / 存储 / 带宽 / 内存） -->
    <section ref="gridRef" class="dash-grid">
      <div class="dash-card">
        <div class="dc-title">通道信息</div>
        <div class="dc-body gauge-row">
          <div v-for="g in gauges" :key="g.label" class="gauge">
            <el-progress
              type="circle"
              :percentage="g.pct"
              :width="92"
              :stroke-width="7"
              :color="g.color"
            >
              <template #default>
                <span class="gauge-pct">{{ g.pct.toFixed(2) }}%</span>
              </template>
            </el-progress>
            <div class="gauge-caption">
              在线数：<b>{{ g.online }}</b
              ><br />
              总{{ g.label }}：<b>{{ g.total }}</b>
            </div>
          </div>
        </div>
      </div>

      <div class="dash-card">
        <div class="dc-title">负载信息</div>
        <div class="dc-body"><div ref="loadRef" class="chart-fill" /></div>
      </div>

      <div class="dash-card">
        <div class="dc-title">CPU 使用</div>
        <div class="dc-body"><div ref="cpuRef" class="chart-fill" /></div>
      </div>

      <div class="dash-card">
        <div class="dc-title">存储使用</div>
        <div class="dc-body disk-body">
          <div v-if="!disks.length" class="empty-hint">暂无数据</div>
          <div v-for="d in disks" :key="d.path" class="disk-row">
            <div class="disk-head">
              <span class="mono disk-path">{{ d.path }}</span>
              <span class="text-dim disk-nums">
                {{ fmtSize(d.used) }} / {{ fmtSize(d.total) }}（{{
                  diskPct(d).toFixed(1)
                }}%）
              </span>
            </div>
            <div class="disk-bar">
              <div
                class="disk-fill"
                :class="{ 'is-high': diskPct(d) >= 85 }"
                :style="{ width: Math.max(diskPct(d), 1.5) + '%' }"
              />
            </div>
          </div>
        </div>
      </div>

      <div class="dash-card">
        <div class="dc-title">带宽使用 (Mbps)</div>
        <div class="dc-body"><div ref="netRef" class="chart-fill" /></div>
      </div>

      <div class="dash-card">
        <div class="dc-title">内存使用</div>
        <div class="dc-body"><div ref="memRef" class="chart-fill" /></div>
      </div>
    </section>
  </div>
</template>

<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref } from "vue";
import * as echarts from "echarts/core";
import { BarChart, LineChart } from "echarts/charts";
import {
  GridComponent,
  LegendComponent,
  TooltipComponent
} from "echarts/components";
import { CanvasRenderer } from "echarts/renderers";
import { deviceApi, metricsApi } from "@biz/api";

echarts.use([
  BarChart,
  LineChart,
  GridComponent,
  TooltipComponent,
  LegendComponent,
  CanvasRenderer
]);

/** 轮询间隔与服务端采样间隔一致：更快只是取到同一份快照，更慢会丢中间点。 */
const POLL_MS = 3000;

const pageRef = ref(null);
const gridRef = ref(null);
const loadRef = ref(null);
const cpuRef = ref(null);
const netRef = ref(null);
const memRef = ref(null);

const loading = ref(false);
const stats = ref(null);
const metrics = ref(null);

/**
 * 最近一次「成功」拿到数据的时间（HH:mm:ss）。
 *
 * <p>只记成功的那次：轮询每 3 秒一次，如果失败也刷新时间戳，
 * 用户看到「最近更新 14:37:52」却不知道数据其实停在 5 分钟前 —— 那比不显示更糟。
 */
const lastUpdated = ref("");

/**
 * 最近一次轮询是否失败。
 *
 * <p>用途是让页头那个状态点从绿色变灰并显示「连接中断」：
 * 值班场景里最怕的是「画面还在、数字是旧的」，必须有一个显式信号。
 * 连续失败 2 次才置位，避免偶发超时让指示器闪烁。
 */
const stale = ref(false);
let consecutiveFailures = 0;
/**
 * 折线历史缓冲（由服务端快照直接覆盖，前端不自行累积）：两端各存一份历史
 * 必然因采样时刻不同而对不齐，表现为 X 轴重复刻度或曲线出现阶梯。
 */
const hist = { t: [], cpu: [], mem: [], rx: [], tx: [] };
let timer = null;
/** 盯网格尺寸，窗口/全屏/侧栏变化都会改它，图表据此重算。 */
let ro = null;
const charts = {};
/*
 * 主题监听。
 *
 * ECharts 不是 CSS：坐标轴、柱/线的颜色在 setOption 那一刻就被画进 canvas 了，
 * 之后换深色或换主题色，图形不会自己变 —— 表现为「设置面板点了没反应，
 * 只有刷新后图表才变色」。这里盯 <html> 的 class/style（深色=class、主题色=style
 * 上的 --el-color-primary），变化后重建一次图表。
 */
let themeObserver = null;
let themeTimer = null;

/**
 * 组件是否已卸载。await 期间用户可能切走页面，此时图表已 dispose，
 * 再 setOption / resize 会在 ECharts 内部拿 null canvas 并抛
 * Cannot read properties of null (reading 'tagName')。
 * 与 disposeCharts 清空 charts 互为双保险：标志位挡异步，清空对象挡遍历。
 */
let unmounted = false;

/**
 * 销毁全部图表并清空句柄。必须清空 charts：只 dispose 不删引用的话，
 * 后续遍历（onResize 的 resize、重复卸载）会再次踩到已销毁的实例。
 */
/** 主题变化后重建图表：颜色在 initCharts 里从 CSS 变量现取，重建才能拿到新值。 */
function retintCharts() {
  if (unmounted || !Object.keys(charts).length) return;
  disposeCharts();
  nextTick(() => {
    if (unmounted) return;
    initCharts();
    updateCharts();
  });
}

function disposeCharts() {
  for (const k of Object.keys(charts)) {
    const c = charts[k];
    delete charts[k];
    try {
      c?.dispose();
    } catch (e) {
      // 已销毁的实例再 dispose 会抛，忽略即可
    }
  }
}

function cssVar(name, fallback) {
  const v = getComputedStyle(document.documentElement)
    .getPropertyValue(name)
    .trim();
  return v || fallback;
}

const gauges = computed(() => {
  const s = stats.value || {};
  const brand = cssVar("--brand-500", "#2f5c94");
  const devPct = pct(s.deviceOnline, s.deviceTotal);
  const chPct = pct(s.channelOnline, s.channelTotal);
  return [
    {
      label: "设备",
      pct: devPct,
      online: s.deviceOnline ?? 0,
      total: s.deviceTotal ?? 0,
      color: brand
    },
    {
      label: "通道",
      pct: chPct,
      online: s.channelOnline ?? 0,
      total: s.channelTotal ?? 0,
      color: brand
    }
  ];
});

const disks = computed(() => metrics.value?.disks || []);

function pct(online, total) {
  return total > 0 ? Math.round(((online || 0) / total) * 10000) / 100 : 0;
}

function diskPct(d) {
  return d.total > 0 ? (d.used / d.total) * 100 : 0;
}

function fmtSize(bytes) {
  if (bytes == null) return "—";
  const gb = bytes / 1024 / 1024 / 1024;
  if (gb >= 1024) return (gb / 1024).toFixed(2) + " TB";
  return gb.toFixed(1) + " GB";
}

async function load(manual = false) {
  if (manual) loading.value = true;
  try {
    const [s, m] = await Promise.all([
      deviceApi.onlineStats().catch(() => null),
      metricsApi.get().catch(() => null)
    ]);
    // 卸载后不能再碰图表：两个 await 期间用户可能切走页面，图表已 dispose，
    // setOption 会在 ECharts 内部拿 null canvas 抛 'tagName' 的 TypeError，
    // 堆栈指向 echarts、极难定位。放在 await 之后判断，让请求自然完成
    if (unmounted) return;
    if (s) stats.value = s;
    if (m) metrics.value = m;
    /*
     * 两个接口都拿到才算「这一轮成功」：只到一个说明另一半已经挂了，
     * 若仍更新时间戳，页头会显示「实时监测」而实际有半屏数据是旧的。
     */
    if (s && m) {
      consecutiveFailures = 0;
      stale.value = false;
      lastUpdated.value = new Date().toLocaleTimeString("zh-CN", {
        hour12: false
      });
    } else {
      // 连续 2 次才报中断：单次超时在移动网络/弱网下太常见，抖一下就变灰反而添噪音
      consecutiveFailures++;
      if (consecutiveFailures >= 2) stale.value = true;
    }
    applyHistory(m?.history);
    updateCharts();
  } finally {
    loading.value = false;
  }
}

/**
 * 用服务端历史铺满缓冲，前端不再追加：服务端已按 3 秒恒定频率保留 60 点，
 * 前端再 push 一个本地时刻的点会与快照重复，表现为 X 轴出现两个相同刻度。
 */
function applyHistory(h) {
  if (!h?.time?.length) return;
  hist.t = [...h.time];
  hist.cpu = [...(h.cpu || [])];
  hist.mem = [...(h.mem || [])];
  hist.rx = [...(h.rx || [])];
  hist.tx = [...(h.tx || [])];
}

function initCharts() {
  // 重复初始化会泄漏：echarts.init 在同一 DOM 上再调会新建实例，
  // 旧实例的 canvas 与监听不回收；keep-alive 反复激活时只会 dispose 最后一份
  if (Object.keys(charts).length) return;
  const ink = cssVar("--ink-400", "#909399");
  const line = cssVar("--line", "#e5e7eb");
  const axisCommon = {
    axisLine: { lineStyle: { color: line } },
    axisTick: { show: false },
    axisLabel: { color: ink, fontSize: 10 },
    splitLine: { lineStyle: { color: line, type: "dashed", opacity: 0.5 } }
  };
  const grid = { left: 34, right: 12, top: 26, bottom: 22 };

  if (loadRef.value) {
    charts.load = echarts.init(loadRef.value);
    charts.load.setOption({
      grid: { left: 40, right: 16, top: 30, bottom: 24 },
      tooltip: { trigger: "axis" },
      xAxis: {
        type: "category",
        data: ["直播", "播放", "录像"],
        ...axisCommon
      },
      yAxis: { type: "value", minInterval: 1, ...axisCommon },
      series: [
        {
          type: "bar",
          data: [],
          barWidth: 34,
          itemStyle: {
            color: cssVar("--brand-500", "#2f5c94"),
            borderRadius: [4, 4, 0, 0]
          },
          label: { show: true, position: "top", color: ink, fontSize: 11 }
        }
      ]
    });
  }

  if (cpuRef.value) {
    charts.cpu = echarts.init(cpuRef.value);
    charts.cpu.setOption(lineOption(grid, axisCommon, "%", 100));
  }

  if (netRef.value) {
    charts.net = echarts.init(netRef.value);
    charts.net.setOption({
      grid,
      tooltip: {
        trigger: "axis",
        valueFormatter: v => (v == null ? "—" : v + " Mbps")
      },
      legend: {
        show: true,
        top: 0,
        right: 4,
        itemWidth: 12,
        itemHeight: 8,
        textStyle: { fontSize: 10, color: ink }
      },
      xAxis: { type: "category", data: [], ...axisCommon },
      yAxis: { type: "value", ...axisCommon },
      series: [
        {
          name: "接收",
          type: "line",
          smooth: true,
          showSymbol: false,
          data: [],
          lineStyle: { width: 2, color: cssVar("--brand-500", "#2f5c94") },
          itemStyle: { color: cssVar("--brand-500", "#2f5c94") },
          areaStyle: { opacity: 0.12, color: cssVar("--brand-500", "#2f5c94") }
        },
        {
          name: "发送",
          type: "line",
          smooth: true,
          showSymbol: false,
          data: [],
          lineStyle: { width: 2, color: cssVar("--online-500", "#17914f") },
          itemStyle: { color: cssVar("--online-500", "#17914f") }
        }
      ]
    });
  }

  if (memRef.value) {
    charts.mem = echarts.init(memRef.value);
    charts.mem.setOption(
      lineOption(grid, axisCommon, "%", 100, cssVar("--accent", "#7c5cff"))
    );
  }
}

function lineOption(grid, axisCommon, unit, max, color) {
  const c = color || cssVar("--brand-500", "#2f5c94");
  return {
    grid,
    tooltip: {
      trigger: "axis",
      valueFormatter: v => (v == null ? "—" : v + unit)
    },
    xAxis: { type: "category", data: [], ...axisCommon },
    yAxis: { type: "value", max, ...axisCommon },
    series: [
      {
        type: "line",
        smooth: true,
        showSymbol: false,
        data: [],
        lineStyle: { width: 2, color: c },
        itemStyle: { color: c },
        areaStyle: { opacity: 0.16, color: c }
      }
    ]
  };
}

function updateCharts() {
  // 卸载后一律不碰：图表已 dispose，setOption 会在 ECharts 内部炸
  if (unmounted) return;
  const m = metrics.value;
  if (charts.load) {
    charts.load.setOption({
      series: [{ data: [m?.live ?? 0, m?.play ?? 0, m?.record ?? 0] }]
    });
  }
  if (charts.cpu) {
    charts.cpu.setOption({
      xAxis: { data: hist.t },
      series: [{ data: hist.cpu }]
    });
  }
  if (charts.net) {
    charts.net.setOption({
      xAxis: { data: hist.t },
      series: [{ data: hist.rx }, { data: hist.tx }]
    });
  }
  if (charts.mem) {
    charts.mem.setOption({
      xAxis: { data: hist.t },
      series: [{ data: hist.mem }]
    });
  }
}

function toggleFullscreen() {
  const el = pageRef.value;
  if (!el) return;
  if (document.fullscreenElement) {
    document.exitFullscreen().catch(() => {});
  } else {
    el.requestFullscreen().catch(() => {});
  }
}

function onResize() {
  /*
   * ResizeObserver 回调被 rAF 包过一层，总比 disconnect() 晚一拍：卸载流程跑完后
   * 这一帧的回调才被调度进来，此时图表已 dispose，resize() 会踩到 null canvas。
   */
  if (unmounted) return;
  for (const c of Object.values(charts)) c.resize();
}

onMounted(async () => {
  unmounted = false;
  await load();
  await nextTick();
  initCharts();
  updateCharts();
  // 直接盯网格尺寸：窗口缩放、进/退全屏、侧栏折叠都会改它。
  // 比分别监听 window 与 fullscreenchange 更全，也不会漏掉非窗口原因引起的重排。
  // rAF 包裹是惯例 —— 在观察回调里同步改布局会触发 ResizeObserver 循环告警。
  ro = new ResizeObserver(() => requestAnimationFrame(onResize));
  if (gridRef.value) ro.observe(gridRef.value);
  // 主题色是逐条 setProperty（1 次主色 + 11 个梯度 + 深色类），会有十几条变更记录，
  // 防抖到一个批次里重建，避免连续 dispose/init 抖动
  themeObserver = new MutationObserver(() => {
    if (themeTimer) clearTimeout(themeTimer);
    themeTimer = setTimeout(retintCharts, 150);
  });
  themeObserver.observe(document.documentElement, {
    attributes: true,
    attributeFilter: ["class", "style"]
  });
  timer = setInterval(() => load(), POLL_MS);
});

onUnmounted(() => {
  // 顺序很重要：先立标志位再清理 —— 标志位挡住在飞行中的异步回调（load 的 await
  // 之后、onResize 的 rAF），清 timer/observer 只能阻止新的回调产生
  unmounted = true;
  if (timer) {
    clearInterval(timer);
    timer = null;
  }
  ro?.disconnect();
  ro = null;
  themeObserver?.disconnect();
  themeObserver = null;
  if (themeTimer) {
    clearTimeout(themeTimer);
    themeTimer = null;
  }
  disposeCharts();
});
</script>

<style scoped>
/*
 * 页头带。左状态、右操作，两端顶住。
 *
 * <p>下边框刻意不加：加一条线就又多一道横缝，正是要消掉的东西。
 * 靠下方卡片的上边缘形成视觉分组已经足够。
 */
.dash-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--sp-4);
  flex-shrink: 0;
  min-height: 30px;
}

.dash-status {
  display: flex;
  align-items: center;
  gap: var(--sp-2);
  min-width: 0;
}

/* 运行状态点：绿=数据在更新，灰=最多 6 秒没拿到过完整数据 */
.status-dot {
  flex: none;
  width: 7px;
  height: 7px;
  background: var(--online-500);
  border-radius: 50%;
  /*
   * 呼吸动画只做 opacity 不做 box-shadow 扩散：
   * 后者每帧都要重绘一圈光晕，16 分屏时（页面还在跑播放器）会掉帧。
   */
  animation: status-pulse 2.4s ease-in-out infinite;
}

.status-dot.is-stale {
  background: var(--ink-300);
  animation: none;
}

@keyframes status-pulse {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.35;
  }
}

/* 尊重系统的「减少动态效果」：静态点 + 文字已经能表达状态 */
@media (prefers-reduced-motion: reduce) {
  .status-dot {
    animation: none;
  }
}

.status-text {
  font-size: var(--fs-sm);
  font-weight: 500;
  color: var(--ink-600);
}

.status-meta {
  font-size: var(--fs-xs);
  color: var(--text-tertiary);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

/* 时间戳与左边的文字之间用中圆点分隔，避免两个灰字糊成一句 */
.status-meta::before {
  content: "·";
  margin-right: var(--sp-2);
  color: var(--ink-300);
}

.dash-actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}

/* 6 卡网格：3 列 × 2 行，吃满剩余高度（小屏降列） */
.dash-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  /* 行高由容器均分 —— 不写 minmax 下限，否则小窗口会把网格撑出滚动条 */
  grid-template-rows: repeat(2, minmax(0, 1fr));
  gap: 14px;
  flex: 1;
  min-height: 0;
}

/*
 * 断点定在 820 而不是 992。
 *
 * <p>卡片内部最小需要的高度是：标题 38 + 环形图 92 + 说明 42 ≈ 182px。
 * 原来在 992 就降到 3 行，于是 1000px 高的窗口只剩 496px 给三行，
 * 每行 125px —— 环形图被切掉一半、坐标轴标签挤在左上角重叠，
 * 整页看着像没做完。改成 820 之后，900px 出头的窗口仍是 2 行，
 * 每行约 195px，刚好放得下。
 */
@media (max-width: 820px) {
  /*
   * 再窄就放不下 3 列（每列不足 260px，图表标题会折行）。
   * 此时改用固定最小行高 + 纵向滚动：宁可滚动，也不把卡片压扁 ——
   * 压扁的图表比多滚一屏难看得多。
   */
  .dash-page {
    flex: none;
  }

  .dash-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    grid-template-rows: none;
    grid-auto-rows: minmax(200px, auto);
    flex: none;
  }
}

@media (max-width: 560px) {
  /* 手机：单列纵向堆叠 */
  .dash-grid {
    grid-template-columns: 1fr;
    grid-auto-rows: minmax(240px, auto);
  }
}

/* 卡片：自家主题（白底、细边、圆角、居中标题） */
.dash-card {
  display: flex;
  flex-direction: column;
  /* 高度交给网格行，不再写 min-height —— 那是底部留空的根因 */
  min-height: 0;
  background: var(--bg-surface);
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  overflow: hidden;
}

/*
 * 卡片标题：左对齐 + 发丝下边框。
 *
 * <p>原来是居中的 —— 居中标题是报表/表单的排版语言，一屏六个居中小标题
 * 会让人以为这是张要打印的表格，也是「像学生作业」的主要来源。
 * 改成左对齐、字号降到 13px、字重下调，让它退到辅助层，把注意力留给图表本身。
 */
.dc-title {
  padding: 11px 16px 10px;
  font-size: var(--fs-sm);
  font-weight: 600;
  color: var(--ink-600);
  letter-spacing: 0.01em;
  text-align: left;
  border-bottom: 1px solid var(--line-soft);
}

.dc-body {
  flex: 1;
  min-height: 0;
  padding: 10px 14px 14px;
}

.chart-fill {
  width: 100%;
  height: 100%;
  /* 不写 min-height：那会让图表比卡片高，把卡片撑开、又留出新的空白 */
}

/* 通道信息：两个圆环并排 */
.gauge-row {
  display: flex;
  align-items: center;
  justify-content: space-around;
  gap: 8px;
}

.gauge {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  /* 不再额外顶部留白：卡片本来就矮，18px 会让说明文字被裁掉 */
  padding-top: 0;
}

.gauge-pct {
  font-size: var(--fs-xs);
  font-weight: 600;
  color: var(--ink-700);
}

.gauge-caption {
  font-size: var(--fs-xs);
  line-height: 1.7;
  color: var(--ink-500);
  text-align: center;
}

.gauge-caption b {
  color: var(--ink-800);
}

/* 存储使用 */
.disk-body {
  display: flex;
  flex-direction: column;
  justify-content: center;
  gap: 16px;
  padding-top: 10px;
}

.disk-row {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.disk-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}

.disk-path {
  font-size: var(--fs-xs);
  font-weight: 600;
  color: var(--ink-700);
}

.disk-nums {
  font-size: var(--fs-xs);
}

.disk-bar {
  height: 14px;
  background: var(--bg-sunken);
  border-radius: 7px;
  overflow: hidden;
}

.disk-fill {
  height: 100%;
  border-radius: 7px;
  background: linear-gradient(90deg, var(--brand-400), var(--brand-500));
  transition: width 0.6s ease;
}

/* 用量过高转警示色（仍属自家主题色系） */
.disk-fill.is-high {
  background: linear-gradient(
    90deg,
    var(--warning-500, #e6a23c),
    var(--danger-500, #e55)
  );
}

.empty-hint {
  text-align: center;
  color: var(--ink-400);
  font-size: var(--fs-xs);
  padding: 30px 0;
}
</style>
