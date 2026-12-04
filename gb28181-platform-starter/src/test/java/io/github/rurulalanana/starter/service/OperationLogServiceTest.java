package io.github.rurulalanana.starter.service;

import io.github.rurulalanana.starter.common.Audit;
import io.github.rurulalanana.starter.config.OperationLogInterceptor;
import io.github.rurulalanana.starter.entity.GbOperationLog;
import io.swagger.v3.oas.annotations.Operation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.method.HandlerMethod;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 操作名称测试。
 *
 * <p>覆盖三条路径：
 * <ul>
 *   <li><b>写入时</b>：从 Controller 方法上的 {@code @Audit} / {@code @Operation.summary} 解析；</li>
 *   <li><b>查询时</b>：历史行（没有存名字）回落到路径前缀推断；</li>
 *   <li><b>源码守卫</b>：扫所有 Controller，接口方法必须带注解 —— 这条防的是
 *       「新增接口忘了写操作名」，原来的手抄映射表就是这么烂掉的。</li>
 * </ul>
 */
class OperationLogServiceTest {

    /** 工程内 Controller 源码目录（surefire 的 user.dir 是模块根目录）。 */
    private static final Path WEB_DIR = Path.of("src/main/java/io/github/rurulalanana/starter/web");

    private static final Pattern CLASS_MAPPING =
            Pattern.compile("@RequestMapping\\(\"([^\"]+)\"\\)");
    private static final Pattern METHOD_MAPPING =
            Pattern.compile("@(?:Get|Post|Put|Delete|Patch)Mapping\\((?:value\\s*=\\s*)?\"([^\"]*)\"");

    /**
     * 刻意不记日志的路径，不要求有操作名。
     *
     * <p>{@code /api/v1/record/auth} 是 nginx 的 auth_request 子请求；
     * {@code /api/v1/stream/info}、{@code /api/v1/device/onlinestats}、
     * {@code /api/v1/system/metrics}、{@code /api/v1/webrtc/**}、{@code /api/v1/oplog/**}
     * 都是高频轮询，见 {@code OperationLogInterceptor} 的排除表。
     */
    private static final List<String> EXCLUDED_PREFIXES = List.of(
            "/api/v1/oplog",
            "/api/v1/webrtc",
            "/api/v1/record/auth",
            "/api/v1/stream/info",
            "/api/v1/device/onlinestats",
            "/api/v1/system/metrics"
    );

    // ---------- 源码守卫：每个接口都得有注解 ----------

    @Test
    @DisplayName("扫 Controller 源码：每个会记日志的接口都带 @Audit 或 @Operation")
    void everyLoggedEndpointIsAnnotated() throws IOException {
        List<String> problems = new ArrayList<>();
        int checked = 0;
        try (Stream<Path> files = Files.list(WEB_DIR)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(file, StandardCharsets.UTF_8);
                String base = classMapping(src);
                Matcher mm = METHOD_MAPPING.matcher(src);
                while (mm.find()) {
                    String full = join(base, mm.group(1));
                    if (isExcluded(full)) {
                        continue;
                    }
                    checked++;
                    if (!hasNameAnnotationNear(src, mm.start())) {
                        problems.add(file.getFileName() + " -> " + full);
                    }
                }
            }
        }
        assertTrue(checked > 100, "只扫到 " + checked + " 个接口，WEB_DIR 可能定位错了");
        assertTrue(problems.isEmpty(),
                "以下接口既没有 @Audit 也没有 @Operation，日志里会显示为空：" + problems);
    }

    // ---------- 写入时：注解解析 ----------

    /** 只有 @Audit 的方法。 */
    static class OnlyAudit {
        @Audit("设备列表")
        public void list() {
            // 反射用，无实现
        }
    }

    /** 只有 @Operation 的方法（工程内 100% 覆盖的那种）。 */
    static class OnlyOperation {
        @Operation(summary = "局域网搜索大华设备")
        public void discover() {
            // 反射用
        }
    }

    /** 两个注解都有时，@Audit 优先（summary 太长时可写短名覆盖）。 */
    static class BothAnnotations {
        @Audit("搜索设备")
        @Operation(summary = "局域网搜索大华设备（组播，仅同网段有效，跨网段请走 IP 段搜索）")
        public void discover() {
            // 反射用
        }
    }

    /** 两个都没有。 */
    static class NoAnnotations {
        public void legacy() {
            // 反射用
        }
    }

    /** summary 超长（注解值必须是编译期常量，所以手写长串）。 */
    static class LongName {
        @Operation(summary = "长名字长名字长名字长名字长名字长名字长名字长名字长名字长名字"
                + "长名字长名字长名字长名字长名字长名字长名字长名字长名字长名字"
                + "长名字长名字长名字长名字长名字长名字长名字长名字长名字长名字"
                + "长名字长名字长名字长名字长名字长名字长名字长名字长名字长名字"
                + "长名字长名字长名字长名字长名字长名字长名字长名字长名字长名字"
                + "长名字长名字长名字长名字长名字长名字长名字长名字长名字长名字"
                + "长名字长名字长名字长名字长名字长名字长名字长名字长名字长名字"
                + "长名字长名字长名字长名字长名字长名字长名字长名字长名字长名字"
                + "长名字长名字长名字长名字长名字长名字长名字长名字长名字长名字"
                + "长名字长名字长名字长名字长名字长名字长名字长名字长名字长名字")
        public void go() {
            // 反射用
        }
    }

    @Test
    @DisplayName("写入时：@Audit 优先于 @Operation.summary")
    void auditAnnotationWins() throws Exception {
        assertEquals("搜索设备", resolve(BothAnnotations.class.getMethod("discover")));
    }

    @Test
    @DisplayName("写入时：没有 @Audit 时回落到 @Operation.summary")
    void fallsBackToOperationSummary() throws Exception {
        assertEquals("局域网搜索大华设备", resolve(OnlyOperation.class.getMethod("discover")));
    }

    @Test
    @DisplayName("写入时：只有 @Audit 也能解析")
    void auditAloneWorks() throws Exception {
        assertEquals("设备列表", resolve(OnlyAudit.class.getMethod("list")));
    }

    @Test
    @DisplayName("写入时：两个注解都没有返回 null，不抛异常")
    void noAnnotationReturnsNull() throws Exception {
        assertNull(resolve(NoAnnotations.class.getMethod("legacy")));
    }

    @Test
    @DisplayName("写入时：超长名字截断到列宽 VARCHAR(128)")
    void longNameIsTruncated() throws Exception {
        String resolved = resolve(LongName.class.getMethod("go"));
        assertNotNull(resolved);
        assertEquals(128, resolved.length());
        assertEquals("...", resolved.substring(125));
    }

    // ---------- 查询时：历史数据兜底 ----------

    @Test
    @DisplayName("查询时：库里存了名字就直接用，不再按路径推断")
    void storedNameWins() {
        GbOperationLog row = new GbOperationLog();
        row.setResource("/api/v1/dahua/ptz/tour");
        row.setOperationName("巡航组");
        assertEquals("巡航组", OperationLogService.toVo(row).getOperationName());
    }

    @Test
    @DisplayName("查询时：历史行为空时回落到前缀推断（不是显示空白）")
    void legacyRowFallsBackToPrefix() {
        GbOperationLog row = new GbOperationLog();
        row.setResource("/api/v1/device/channellist");
        row.setOperationName(null);
        assertEquals("设备操作", OperationLogService.toVo(row).getOperationName());
    }

    @Test
    @DisplayName("查询时：空白字符串等同 null，也走兜底")
    void blankNameFallsBack() {
        GbOperationLog row = new GbOperationLog();
        row.setResource("/api/v1/vision/status");
        row.setOperationName("   ");
        assertEquals("AI 检测", OperationLogService.toVo(row).getOperationName());
    }

    // ---------- 前缀兜底 ----------

    @Test
    @DisplayName("路径变量命中前缀兜底：/api/v1/cloudrecord/file/123 仍归到云端录像")
    void pathVariablesFallBackToPrefix() {
        assertEquals("云端录像", OperationLogService.operationNameOf("/api/v1/cloudrecord/file/123"));
        assertEquals("云端录像计划", OperationLogService.operationNameOf("/api/v1/cloudrecord/plan/list"));
        assertEquals("回放操作", OperationLogService.operationNameOf("/api/v1/playback/download/progress"));
        assertEquals("大华设备", OperationLogService.operationNameOf("/api/v1/dahua/register/adopt"));
    }

    @Test
    @DisplayName("长前缀优先：/cloudrecord/plan 不会被 /cloudrecord 抢走")
    void longerPrefixWins() {
        // 这两条前缀互不包含，真正的风险是「排序由 Map 散列决定」——
        // 换 JVM 实现后若 /cloudrecord 先命中，这里会变成「云端录像」。
        for (int i = 0; i < 50; i++) {
            assertEquals("云端录像计划",
                    OperationLogService.operationNameOf("/api/v1/cloudrecord/plan/channellist"),
                    "第 " + i + " 次迭代结果不一致，前缀顺序不稳定");
        }
    }

    @Test
    @DisplayName("段边界：/api/v1/record 不能命中 /api/v1/recordings")
    void prefixMatchesOnSegmentBoundary() {
        assertEquals("录像操作", OperationLogService.operationNameOf("/api/v1/record/auth"));
        // 未登记的路径族必须以段边界为准，不能因为字母前缀相同就被归错类
        assertNull(OperationLogService.operationNameOf("/api/v1/recordings"));
        assertNull(OperationLogService.operationNameOf("/api/v1/usersettings"));
        assertEquals("用户操作", OperationLogService.operationNameOf("/api/v1/user/apikey"));
    }

    @Test
    @DisplayName("空值与未知路径返回 null，不抛异常")
    void nullAndUnknownAreSafe() {
        assertNull(OperationLogService.operationNameOf(null));
        assertNull(OperationLogService.operationNameOf(""));
        assertNull(OperationLogService.operationNameOf("/actuator/info"));
        assertNotNull(OperationLogService.operationNameOf("/api/v1/health"));
    }

    // ---------- 源码扫描辅助 ----------

    /** 类级 {@code @RequestMapping("...")}；没有则返回空串。 */
    private static String classMapping(String source) {
        Matcher cm = CLASS_MAPPING.matcher(source);
        return cm.find() ? cm.group(1) : "";
    }

    /**
     * 注解是否紧邻映射注解之前。
     *
     * <p>用「向前回看一段文本」而不是精确解析，是因为这里只需要一个守卫：
     * 有人写了 {@code @GetMapping} 却漏了操作名。回看窗口取得足够大（覆盖
     * {@code @Operation} 的多行描述），误判方向是<b>偏宽松</b>（当成有注解），
     * 不会让正常代码误报。
     */
    private static boolean hasNameAnnotationNear(String source, int mappingIndex) {
        int from = Math.max(0, mappingIndex - 1200);
        String window = source.substring(from, mappingIndex);
        return window.contains("@Audit") || window.contains("@Operation");
    }

    private static String join(String base, String sub) {
        if (sub == null || sub.isEmpty()) {
            return base;
        }
        if (base == null || base.isEmpty()) {
            return sub;
        }
        return base.endsWith("/") || sub.startsWith("/") ? base + sub : base + "/" + sub;
    }

    private static boolean isExcluded(String path) {
        return EXCLUDED_PREFIXES.stream().anyMatch(path::startsWith);
    }

    /**
     * 复用生产代码里的解析逻辑（反射调用私有静态方法，避免测试再实现一遍）。
     *
     * <p>{@link HandlerMethod} 需要一个 bean 实例，这里用无参构造造一个 ——
     * 被测方法只读方法上的注解，不碰实例状态。
     */
    private static String resolve(Method method) throws Exception {
        Method target = OperationLogInterceptor.class
                .getDeclaredMethod("resolveOperationName", Object.class);
        target.setAccessible(true);
        Object bean = method.getDeclaringClass().getDeclaredConstructor().newInstance();
        return (String) target.invoke(null, new HandlerMethod(bean, method));
    }
}
