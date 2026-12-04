package io.github.rurulalanana.starter.common;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 操作日志里的「操作名称」。
 *
 * <p>标在 Controller 方法上，{@code OperationLogInterceptor} 写入日志时读取并存库。
 * 放在方法上是刻意的：<b>新增接口时就在眼前</b>，不会像独立映射表那样被忘掉
 * —— 漏写的后果是列表显示 {@code —}，既不报错也不影响请求，只能靠人翻页面发现。
 *
 * <p>解析优先级（见 {@code OperationLogInterceptor#resolveOperationName}）：
 * <ol>
 *   <li>本注解 {@code @Audit} —— 短名，用于 {@code @Operation.summary} 过长或带解释的接口</li>
 *   <li>{@code @Operation.summary}（Swagger）—— 工程内已 100% 覆盖，一般不用再写 {@code @Audit}</li>
 *   <li>路径前缀兜底（{@code OperationLogService.operationNameOf}）—— 仅用于历史数据与
 *       路径变量接口，新接口不该依赖它</li>
 * </ol>
 *
 * <p><b>为什么存库而不在查询时按路径推断</b>：路径推断只能靠前缀猜，
 * {@code /api/v1/dahua/ptz/tour} 和 {@code /api/v1/dahua/ptz/scan} 会被归成同一个名字，
 * 且一旦接口下线、映射被清掉，历史日志的名字就跟着变了。库里的名字是写入那一刻的事实。
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Audit {

    /** 操作名称，如「设备列表」「云台控制」。建议不超过 12 个汉字。 */
    String value();
}
