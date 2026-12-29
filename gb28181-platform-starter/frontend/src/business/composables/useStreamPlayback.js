/**
 * 每个播放器独立限制会话重建次数。停流期间用户关闭、切流或发起新重建时，
 * 原来的异步任务作废，不能在收到 stop 响应后重新点播。
 */
export function useStreamPlayback({
  maxRetry = 2,
  stopSession,
  replay,
  onExhausted,
  onRebuilding
} = {}) {
  let count = 0;
  let revision = 0;
  function reset() {
    ++revision;
    count = 0;
  }

  async function handleStall() {
    if (count >= maxRetry) {
      onExhausted?.();
      return false;
    }
    const ticket = ++revision;
    count += 1;
    onRebuilding?.(count, maxRetry);
    try {
      await stopSession?.();
    } catch {
      // 设备可能已经主动关闭会话。
    }
    if (ticket !== revision) return false;
    await replay?.();
    return true;
  }

  return { handleStall, reset, refund: reset };
}
