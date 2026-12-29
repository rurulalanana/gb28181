package io.github.rurulalanana.starter.dto;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PageQueryTest {
    @Test
    void handlesLargeAndUnpagedWindows() {
        var values = List.of("A", "B", "C");
        assertEquals(List.of("B", "C"), PageQuery.slice(values, 1, Integer.MAX_VALUE));
        assertEquals(List.of(), PageQuery.slice(values, 3, Integer.MAX_VALUE));
        assertEquals(List.of("A"), PageQuery.slice(values, -1, 1));
        assertEquals(values, PageQuery.slice(values, 1, 0));
    }
}
