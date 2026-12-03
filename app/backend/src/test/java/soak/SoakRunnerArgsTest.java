package soak;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoakRunnerArgsTest {

    @Test
    void theDefaultIsTheBaselineFourRunsOfFortyFiveMinutes() {
        SoakRunner.Args a = SoakRunner.parse(new String[0]);
        assertEquals(List.of(1L, 1L, 2L, 3L), a.seeds());
        assertEquals(45, a.minutes());
        assertFalse(a.screening());
        assertTrue(a.out().getFileName().toString().endsWith("-baseline"));
    }

    @Test
    void underFortyFiveMinutesIsAlwaysScreening() {
        SoakRunner.Args a = SoakRunner.parse(new String[] {"--minutes", "30", "--label", "skew1", "--seeds", "4,5"});
        assertTrue(a.screening());
        assertEquals(List.of(4L, 5L), a.seeds());
        assertTrue(a.out().getFileName().toString().endsWith("-skew1-screening"));
        assertTrue(SoakRunner.parse(new String[] {"--screening"}).screening());
    }

    @Test
    void setsAreCollectedAndBadArgumentsRefused() {
        SoakRunner.Args a = SoakRunner.parse(new String[] {"--set", "BOTS_MAKER_LEVELS=12", "--set", "BOTS_TREND_QTY=40"});
        assertEquals(List.of("BOTS_MAKER_LEVELS=12", "BOTS_TREND_QTY=40"), a.sets());
        assertThrows(IllegalArgumentException.class, () -> SoakRunner.parse(new String[] {"--minutes", "0"}));
        assertThrows(IllegalArgumentException.class, () -> SoakRunner.parse(new String[] {"--label", "a b"}));
        assertThrows(IllegalArgumentException.class, () -> SoakRunner.parse(new String[] {"--port", "8080"}));
        assertThrows(IllegalArgumentException.class, () -> SoakRunner.parse(new String[] {"--seeds"}));
    }
}
