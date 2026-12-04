package io.github.rurulalanana.starter.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.github.rurulalanana.starter.common.TimeFormats;
import io.github.rurulalanana.starter.entity.GbOperationLog;
import io.github.rurulalanana.starter.mapper.GbOperationLogMapper;
import io.github.rurulalanana.starter.vo.OpLogVo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 操作日志服务：记录管理接口调用、分页查询、清空与过期清理。
 *
 * <p>参考 LiveGBS 的「操作日志」：记录调用方式（HTTP GET/POST）、资源路径、
 * 远端地址、结果、用时与操作人，并把资源路径映射成中文操作名，
 * 便于排查「谁在什么时候调了什么」。
 *
 * <p>写入失败绝不向上抛（日志是旁路功能，不能影响正常请求）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OperationLogService {

    private final GbOperationLogMapper logMapper;

    /**
     * 前缀兜底：<b>只用于历史数据</b>（本列引入之前写入的行）与路径变量接口。
     *
     * <p>新接口的操作名由 {@code @Audit} / {@code @Operation.summary} 在写入时解析，
     * 不需要在这里登记 —— 原来那张 130 条的精确映射表就是这么烂掉的：
     * 它躺在另一个文件里，新增接口时不写不报错，只是列表显示 {@code —}。
     *
     * <p>必须是<b>有序</b> List 且按长度降序（长前缀优先）。
     * 原实现用 {@code Map.ofEntries} 装前缀，注释写「长前缀在前，先匹配」——
     * 但 {@code Map.ofEntries} 的迭代顺序在规范里未定义，实际由散列决定。
     * 只要存在包含关系（{@code /cloudrecord} 与 {@code /cloudrecord/plan}），
     * 命中的是哪一条就随实现变化，结果不可复现。
     */
    private static final List<Map.Entry<String, String>> OPERATION_PREFIXES = sortByKeyLengthDesc(List.of(
            Map.entry("/api/v1/cloudrecord/plan", "云端录像计划"),
            Map.entry("/api/v1/cloudrecord", "云端录像"),
            Map.entry("/api/v1/cascade", "级联操作"),
            Map.entry("/api/v1/device", "设备操作"),
            Map.entry("/api/v1/stream", "流媒体操作"),
            Map.entry("/api/v1/playback", "回放操作"),
            Map.entry("/api/v1/control", "设备控制"),
            Map.entry("/api/v1/record", "录像操作"),
            Map.entry("/api/v1/alarm", "报警操作"),
            Map.entry("/api/v1/vision", "AI 检测"),
            Map.entry("/api/v1/dahua", "大华设备"),
            Map.entry("/api/v1/decode", "解码上墙"),
            Map.entry("/api/v1/menu", "菜单管理"),
            Map.entry("/api/v1/role", "角色权限"),
            Map.entry("/api/v1/user", "用户操作"),
            Map.entry("/api/v1/config", "系统配置"),
            Map.entry("/api/v1/acl", "访问控制"),
            Map.entry("/api/v1/captcha", "验证码"),
            Map.entry("/api/v1/tls", "国密 TLS"),
            Map.entry("/api/v1/system", "系统监控"),
            Map.entry("/api/v1/share", "分享播放"),
            Map.entry("/api/v1/webrtc", "WebRTC"),
            Map.entry("/api/v1/oplog", "操作日志"),
            Map.entry("/api/v1/health", "健康检查")
    ));

    /** 前缀按长度降序（长前缀优先匹配），保证包含关系的两条前缀结果稳定。 */
    private static List<Map.Entry<String, String>> sortByKeyLengthDesc(List<Map.Entry<String, String>> in) {
        return in.stream()
                .sorted((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()))
                .toList();
    }

    /**
     * 从资源路径推断中文操作名（未识别返回 {@code null}）。
     *
     * <p>这是<b>兜底</b>，不是主要来源：正常写入的行已有 {@code operation_name}。
     * 前缀命中要求「段边界」，{@code /api/v1/record} 不能命中 {@code /api/v1/recordings}。
     */
    public static String operationNameOf(String resource) {
        if (resource == null || resource.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> e : OPERATION_PREFIXES) {
            if (startsWithSegment(resource, e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    /** {@code resource} 是否以 {@code prefix} 开头且恰好停在段边界上。 */
    private static boolean startsWithSegment(String resource, String prefix) {
        if (!resource.startsWith(prefix)) {
            return false;
        }
        return resource.length() == prefix.length() || resource.charAt(prefix.length()) == '/';
    }

    /** 记录一条操作日志（同步写，失败仅记 warn）。 */
    public void record(String method, String resource, String remoteAddr, String result,
                       long durationMs, String operator) {
        record(method, null, resource, remoteAddr, result, durationMs, operator, null);
    }

    /**
     * 记录一条操作日志（含请求参数）。
     *
     * @param operationName 由注解解析出的中文操作名；{@code null} 表示未标注，
     *                      查询时会回落到路径前缀推断
     * @param params        已脱敏、已截断的请求参数；可为 {@code null}
     */
    public void record(String method, String operationName, String resource, String remoteAddr,
                       String result, long durationMs, String operator, String params) {
        try {
            GbOperationLog entry = new GbOperationLog();
            entry.setMethod(method);
            entry.setOperationName(operationName);
            entry.setResource(resource);
            entry.setRemoteAddr(remoteAddr);
            entry.setResult(result);
            entry.setDurationMs((int) Math.min(durationMs, Integer.MAX_VALUE));
            entry.setOperator(operator);
            entry.setParams(params);
            entry.setCreateTime(LocalDateTime.now());
            logMapper.insert(entry);
        } catch (Exception e) {
            log.warn("写入操作日志失败：{} {} -> {}", method, resource, e.toString());
        }
    }

    /** 分页查询（游标语义：start 偏移 + limit 页大小，limit=0 不分页）。 */
    public List<OpLogVo> list(String method, String keyword, LocalDateTime begin, LocalDateTime end,
                              int start, int limit) {
        var query = baseQuery(method, keyword, begin, end).orderByDesc(GbOperationLog::getId);
        if (limit > 0) {
            query.last("limit " + limit + " offset " + Math.max(start, 0));
        }
        return logMapper.selectList(query).stream().map(OperationLogService::toVo).toList();
    }

    /** 查询条件组装（list 与 count 共用）。 */
    private static com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<GbOperationLog> baseQuery(
            String method, String keyword, LocalDateTime begin, LocalDateTime end) {
        var query = Wrappers.<GbOperationLog>lambdaQuery();
        if (method != null && !method.isBlank() && !"all".equalsIgnoreCase(method)) {
            query.eq(GbOperationLog::getMethod, method);
        }
        if (keyword != null && !keyword.isBlank()) {
            query.and(w -> w.like(GbOperationLog::getResource, keyword)
                    .or().like(GbOperationLog::getRemoteAddr, keyword)
                    .or().like(GbOperationLog::getOperator, keyword));
        }
        if (begin != null) {
            query.ge(GbOperationLog::getCreateTime, begin);
        }
        if (end != null) {
            query.le(GbOperationLog::getCreateTime, end);
        }
        return query;
    }

    /** 符合条件的总条数。 */
    public long count(String method, String keyword, LocalDateTime begin, LocalDateTime end) {
        return logMapper.selectCount(baseQuery(method, keyword, begin, end));
    }

    /** 清空全部操作日志（带 id > 0 条件，规避全表删除拦截）。 */
    public int clear() {
        return logMapper.delete(Wrappers.<GbOperationLog>lambdaQuery().gt(GbOperationLog::getId, 0));
    }

    /**
     * 清理过期日志（默认保留 7 天）。
     *
     * <p>由 {@code PlatformScheduler} 定期调用；保留天数可用
     * {@code gb28181.starter.oplog-retain-days} 配置。
     */
    public int purgeExpired(int retainDays) {
        LocalDateTime deadline = LocalDateTime.now().minusDays(Math.max(retainDays, 1));
        return logMapper.delete(Wrappers.<GbOperationLog>lambdaQuery()
                .lt(GbOperationLog::getCreateTime, deadline));
    }

    /** 实体 → VO。 */
    public static OpLogVo toVo(GbOperationLog e) {
        OpLogVo vo = new OpLogVo();
        vo.setId(e.getId());
        vo.setMethod(e.getMethod());
        // 写入时已解析好的名字优先；历史行（本列引入前写入）为 NULL，退回前缀推断
        String name = e.getOperationName();
        vo.setOperationName(name == null || name.isBlank()
                ? operationNameOf(e.getResource())
                : name);
        vo.setResource(e.getResource());
        vo.setRemoteAddr(e.getRemoteAddr());
        vo.setResult(e.getResult());
        vo.setDurationMs(e.getDurationMs());
        vo.setOperator(e.getOperator());
        // 请求参数：审计的核心信息（改了什么），不返回出去等于没记
        vo.setParams(e.getParams());
        // 只 replace('T',' ') 不够：纳秒会留着（2026-11-02 15:48:51.624609865），
        // 所以必须走 TimeFormats 统一成 yyyy-MM-dd HH:mm:ss
        vo.setCreateTime(TimeFormats.toDisplay(e.getCreateTime()));
        return vo;
    }
}
