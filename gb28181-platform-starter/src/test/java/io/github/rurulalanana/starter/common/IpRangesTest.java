package io.github.rurulalanana.starter.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link IpRanges} 的解析测试。
 *
 * <p>重点在两处容易错的地方：
 * <ul>
 *   <li><b>不静默截断</b>：超过上限必须报错。截断会让人以为「那段里没有设备」，
 *       而实际是没搜。</li>
 *   <li><b>/24 跳过网络号与广播地址</b>：{@code .0} 与 {@code .255} 上不会有摄像机，
 *       探测它们只是白等一轮超时。</li>
 * </ul>
 */
class IpRangesTest {

    @Test
    @DisplayName("单个 IP 原样返回")
    void singleIp() {
        assertEquals(List.of("192.168.10.156"), IpRanges.parse("192.168.10.156"));
        assertEquals(List.of("10.0.0.1"), IpRanges.parse("  10.0.0.1  "));
    }

    @Test
    @DisplayName("闭区间包含两端")
    void rangeIsInclusive() {
        List<String> ips = IpRanges.parse("192.168.10.1-192.168.10.5");
        assertEquals(5, ips.size());
        assertEquals("192.168.10.1", ips.get(0));
        assertEquals("192.168.10.5", ips.get(4));
    }

    @Test
    @DisplayName("简写区间：192.168.10.1-254 等价于完整写法")
    void shorthandRange() {
        assertEquals(IpRanges.parse("192.168.10.1-192.168.10.254"),
                IpRanges.parse("192.168.10.1-254"));
    }

    @Test
    @DisplayName("/24 跳过网络号与广播地址，共 254 个")
    void cidr24SkipsNetworkAndBroadcast() {
        List<String> ips = IpRanges.parse("192.168.10.0/24");
        assertEquals(254, ips.size());
        assertEquals("192.168.10.1", ips.get(0));
        assertEquals("192.168.10.254", ips.get(253));
        assertTrue(!ips.contains("192.168.10.0"), "不该包含网络号");
        assertTrue(!ips.contains("192.168.10.255"), "不该包含广播地址");
    }

    @Test
    @DisplayName("末段通配等价于 /24")
    void wildcardEqualsCidr24() {
        assertEquals(IpRanges.parse("192.168.10.0/24"), IpRanges.parse("192.168.10.*"));
    }

    @Test
    @DisplayName("/32 就是单个地址")
    void cidr32() {
        assertEquals(List.of("192.168.10.7"), IpRanges.parse("192.168.10.7/32"));
    }

    @Test
    @DisplayName("逗号、中文逗号、空格混写都支持")
    void mixedSeparators() {
        List<String> ips = IpRanges.parse("10.0.0.1, 10.0.0.2，10.0.0.3 10.0.0.4");
        assertEquals(List.of("10.0.0.1", "10.0.0.2", "10.0.0.3", "10.0.0.4"), ips);
    }

    @Test
    @DisplayName("重复地址去重，顺序保持")
    void duplicatesRemoved() {
        assertEquals(List.of("10.0.0.1", "10.0.0.2"),
                IpRanges.parse("10.0.0.1,10.0.0.2,10.0.0.1"));
    }

    @Test
    @DisplayName("空输入返回空列表（= 走组播模式）")
    void blankReturnsEmpty() {
        assertTrue(IpRanges.parse(null).isEmpty());
        assertTrue(IpRanges.parse("").isEmpty());
        assertTrue(IpRanges.parse("   ").isEmpty());
    }

    @Test
    @DisplayName("超过上限必须报错，不能静默截断")
    void overLimitThrows() {
        BizException e = assertThrows(BizException.class,
                () -> IpRanges.parse("10.0.0.0/23"), "/23 是 510 个地址，必须拒绝");
        assertTrue(e.getMessage().contains("/24"), "错误信息要告诉用户怎么改：" + e.getMessage());

        BizException e2 = assertThrows(BizException.class,
                () -> IpRanges.parse("10.0.0.1-10.0.1.100"), "256 以上必须拒绝");
        assertTrue(e2.getMessage().contains(String.valueOf(IpRanges.MAX_ADDRESSES)));
    }

    @Test
    @DisplayName("恰好 256 个地址允许（等于 SDK 结构体容量）")
    void exactlyMaxIsAllowed() {
        assertEquals(IpRanges.MAX_ADDRESSES, IpRanges.parse("10.0.0.0-10.0.0.255").size());
    }

    @Test
    @DisplayName("非法输入报错，不返回 0.0.0.0 这类伪地址")
    void invalidThrows() {
        assertThrows(BizException.class, () -> IpRanges.parse("192.168.10"));
        assertThrows(BizException.class, () -> IpRanges.parse("192.168.10.256"));
        assertThrows(BizException.class, () -> IpRanges.parse("abc.def.ghi.jkl"));
        assertThrows(BizException.class, () -> IpRanges.parse("192.168.10.0/abc"));
        assertThrows(BizException.class, () -> IpRanges.parse("192.168.10.5-192.168.10.1"),
                "起点大于终点要报错");
        assertThrows(BizException.class, () -> IpRanges.parse("192.168.*.1"),
                "只支持末段通配");
    }
}
