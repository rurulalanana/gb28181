package io.github.rurulalanana.starter.service;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RecordPlanWindowTest {
    private final RecordPlanService plans = new RecordPlanService(null, null, null);
    private final LocalDateTime monday = LocalDateTime.of(2026, 12, 28, 22, 0);

    @Test
    void midnightAndExclusiveEnd() {
        String overnight = "[[{\"s1\":\"22:00\",\"e1\":\"02:00\"}]]";
        assertFalse(plans.inPlanWindow(overnight, monday.minusMinutes(1)));
        assertTrue(plans.inPlanWindow(overnight, monday));
        assertTrue(plans.inPlanWindow(overnight, monday.plusMinutes(239)));
        assertFalse(plans.inPlanWindow(overnight, monday.plusHours(4)));
    }

    @Test
    void onlyZeroMinutesAllowedAtHour24() {
        assertTrue(plans.inPlanWindow("[[{\"s1\":\"00:00\",\"e1\":\"24:00\"}]]", monday));
        assertFalse(plans.inPlanWindow("[[{\"s1\":\"00:00\",\"e1\":\"24:59\"}]]", monday));
        assertFalse(plans.inPlanWindow("bad json", monday));
    }

    @Test
    void validateFullWeekBeforeSaving() {
        String week = "[[{\"s1\":\"22:00\",\"e1\":\"02:00\"}],[],[],[],[],[],[]]";
        assertDoesNotThrow(() -> RecordPlanService.validatePlan(week));
        for (String bad : java.util.List.of("[]", "{}", week + "[]", week.replace("02:00", "24:59"),
                week.replace("s1", "s2"), week.replace("02:00", "22:00"))) {
            assertThrows(io.github.rurulalanana.starter.common.BizException.class,
                    () -> RecordPlanService.validatePlan(bad));
        }
    }

}
