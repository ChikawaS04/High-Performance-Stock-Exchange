package soak;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StepSeriesTest {

    @Test
    void valueBeforeAnyChangeIsTheInitialValue() {
        StepSeries s = new StepSeries(7);
        assertEquals(7, s.valueAt(0));
        s.set(100, 3);
        assertEquals(7, s.valueAt(99));
        assertEquals(3, s.valueAt(100));
        assertEquals(3, s.valueAt(1_000));
    }

    @Test
    void lastWriteAtOneInstantWins() {
        StepSeries s = new StepSeries(0);
        s.set(10, 1);
        s.set(10, 2);
        assertEquals(2, s.valueAt(10));
        assertEquals(10, s.window(0, 20).timeWhere(v -> v == 2));
    }

    @Test
    void timeGoingBackwardsIsRefused() {
        StepSeries s = new StepSeries(0);
        s.set(10, 1);
        assertThrows(IllegalArgumentException.class, () -> s.set(9, 2));
    }

    @Test
    void windowClipsChangesBeforeTheStartAndAtOrAfterTheEnd() {
        StepSeries s = new StepSeries(0);
        s.set(5, 4);      // before the window: the value it opens with
        s.set(20, 9);
        s.set(40, 1);     // at the end: ignored
        StepSeries.Window w = s.window(10, 40);
        assertEquals(30, w.durationNanos());
        assertEquals(10, w.timeWhere(v -> v == 4));
        assertEquals(20, w.timeWhere(v -> v == 9));
        assertEquals(0, w.timeWhere(v -> v == 1));
    }

    @Test
    void percentilesAreTimeWeightedNotFrameWeighted() {
        StepSeries s = new StepSeries(0);
        s.set(0, 10);     // holds 90 of 100
        s.set(90, 1);     // ten frames of 1 in the last 10
        for (int i = 91; i < 100; i++) s.set(i, 1);
        StepSeries.Window w = s.window(0, 100);
        assertEquals(10, w.percentile(0.5));
        assertEquals(1, w.percentile(0.05));
        assertEquals(10, w.percentile(0.95));
        assertEquals(1, w.percentile(0));
        assertEquals(10, w.percentile(1));
    }

    @Test
    void emptyWindowPercentileIsTheValueAtItsStart() {
        StepSeries s = new StepSeries(0);
        s.set(5, 3);
        assertEquals(3, s.window(8, 8).percentile(0.5));
    }
}
