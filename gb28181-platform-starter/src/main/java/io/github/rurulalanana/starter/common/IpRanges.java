package io.github.rurulalanana.starter.common;

import java.util.ArrayList;
import java.util.List;

/**
 * IPv4 地址段解析（给「按 IP 段搜索设备」用）。
 *
 * <p>支持的写法：
 * <ul>
 *   <li>{@code 192.168.10.156} —— 单个地址</li>
 *   <li>{@code 192.168.10.1-192.168.10.254} —— 闭区间</li>
 *   <li>{@code 192.168.10.*} / {@code 192.168.10.0/24} —— 整段（跳过网络号与广播地址）</li>
 *   <li>上面几种用逗号或空格混写：{@code 10.0.0.5, 192.168.10.0/24}</li>
 * </ul>
 *
 * <p><b>为什么要限制数量</b>：搜索是逐 IP 单播探测，一个 /16 就是 6.5 万个包。
 * 大华 SDK 的结构体本身也只装得下 256 个（{@code DEVICE_IP_SEARCH_INFO.szIPArr}），
 * 所以超过上限直接报错，而不是悄悄截断 —— 截断会让人以为「那段里没有设备」。
 */
public final class IpRanges {

    /** 单次搜索允许的最大地址数，与大华 SDK 的结构体容量一致。 */
    public static final int MAX_ADDRESSES = 256;

    private IpRanges() {
    }

    /**
     * 解析成具体地址列表。
     *
     * @param expression 用户输入（可为 {@code null}/空，返回空列表）
     * @return 去重后的地址列表，顺序保持输入顺序
     * @throws BizException 格式非法，或地址数超过 {@link #MAX_ADDRESSES}
     */
    public static List<String> parse(String expression) {
        if (expression == null || expression.isBlank()) {
            return List.of();
        }
        // 逗号、中文逗号、空格、换行都当分隔符：用户多半是从文档里粘过来的
        String[] parts = expression.trim().split("[,，\\s]+");
        List<String> out = new ArrayList<>();
        for (String part : parts) {
            if (part.isBlank()) {
                continue;
            }
            appendSegment(part.trim(), out);
            if (out.size() > MAX_ADDRESSES) {
                throw BizException.badRequest("单次最多搜索 " + MAX_ADDRESSES
                        + " 个地址，当前输入已超过该上限。请缩小范围（例如用 /24 而不是 /16）");
            }
        }
        return out.stream().distinct().toList();
    }

    private static void appendSegment(String seg, List<String> out) {
        if (seg.contains("/")) {
            appendCidr(seg, out);
        } else if (seg.contains("-")) {
            appendRange(seg, out);
        } else if (seg.contains("*")) {
            appendWildcard(seg, out);
        } else {
            // 先 toInt 校验格式，再转回点分十进制（用户可能写了前导零之类）
            out.add(toIp(toInt(seg, seg)));
        }
    }

    /** {@code 192.168.10.0/24}：跳过网络号（.0）与广播地址（.255）。 */
    private static void appendCidr(String seg, List<String> out) {
        int slash = seg.indexOf('/');
        String base = seg.substring(0, slash);
        int prefix;
        try {
            prefix = Integer.parseInt(seg.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            throw BizException.badRequest("IP 段格式错误：" + seg + "（掩码位数不是数字）");
        }
        if (prefix < 24 || prefix > 32) {
            // /23 及更大范围会超过 256 个地址，与 SDK 容量冲突；直接拒绝而不是截断
            throw BizException.badRequest("IP 段 " + seg + " 过大，请使用 /24 ~ /32");
        }
        long network = toInt(base, seg) & maskOf(prefix);
        long broadcast = network | (~maskOf(prefix) & 0xFFFFFFFFL);
        if (prefix == 32) {
            out.add(toIp(network));
            return;
        }
        for (long ip = network + 1; ip < broadcast; ip++) {
            out.add(toIp(ip));
        }
    }

    /** {@code 192.168.10.1-192.168.10.254} 或 {@code 192.168.10.1-254}。 */
    private static void appendRange(String seg, List<String> out) {
        int dash = seg.indexOf('-');
        String left = seg.substring(0, dash).trim();
        String right = seg.substring(dash + 1).trim();
        long start = toInt(left, seg);
        long end;
        if (right.contains(".")) {
            end = toInt(right, seg);
        } else {
            // 简写「最后一段」：192.168.10.1-254
            int lastDot = left.lastIndexOf('.');
            if (lastDot < 0) {
                throw BizException.badRequest("IP 段格式错误：" + seg);
            }
            end = toInt(left.substring(0, lastDot + 1) + right, seg);
        }
        if (start > end) {
            throw BizException.badRequest("IP 段起点大于终点：" + seg);
        }
        for (long ip = start; ip <= end; ip++) {
            out.add(toIp(ip));
        }
    }

    /** {@code 192.168.10.*}：等价于 /24，同样跳过网络号与广播地址。 */
    private static void appendWildcard(String seg, List<String> out) {
        if (!seg.endsWith(".*")) {
            throw BizException.badRequest("只支持末段通配，例如 192.168.10.*，收到：" + seg);
        }
        appendCidr(seg.substring(0, seg.length() - 1) + "0/24", out);
    }

    /** 点分十进制 → 32 位无符号整数；非法时报错而不是返回 0（0.0.0.0 会被当成合法地址）。 */
    private static long toInt(String ip, String original) {
        String[] octets = ip.split("\\.");
        if (octets.length != 4) {
            throw BizException.badRequest("IP 地址格式错误：" + original);
        }
        long value = 0;
        for (String octet : octets) {
            int v;
            try {
                v = Integer.parseInt(octet.trim());
            } catch (NumberFormatException e) {
                throw BizException.badRequest("IP 地址格式错误：" + original);
            }
            if (v < 0 || v > 255) {
                throw BizException.badRequest("IP 地址超出 0~255：" + original);
            }
            value = (value << 8) | v;
        }
        return value;
    }

    private static long maskOf(int prefix) {
        return prefix == 0 ? 0 : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
    }

    /** 32 位无符号整数 → 点分十进制。 */
    private static String toIp(long value) {
        return ((value >> 24) & 0xFF) + "." + ((value >> 16) & 0xFF) + "."
                + ((value >> 8) & 0xFF) + "." + (value & 0xFF);
    }
}
