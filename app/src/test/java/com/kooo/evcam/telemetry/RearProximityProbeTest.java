package com.kooo.evcam.telemetry;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RearProximityProbeTest {

    @Test
    public void matchesProximityNameIncludesRadarAndExcludesPassenger() {
        assertTrue(RearProximityProbe.matchesProximityName("PAS_FUNC_RADAR_DISTANCE"));
        assertTrue(RearProximityProbe.matchesProximityName("SETTING_FUNC_PDC_REAR_LEFT"));
        assertTrue(RearProximityProbe.matchesProximityName("ID_ZEEKR_USS_OBSTACLE_DIST"));
        assertTrue(RearProximityProbe.matchesProximityName("SENSOR_TYPE_SONAR_REAR"));
        assertTrue(RearProximityProbe.matchesProximityName("SETTING_FUNC_PAS_SWITCH"));

        assertFalse(RearProximityProbe.matchesProximityName("DOOR_PASSENGER"));
        assertFalse(RearProximityProbe.matchesProximityName("SETTING_FUNC_PASSENGER_SEAT"));
        assertFalse(RearProximityProbe.matchesProximityName("GLOVEBOX_PASSWORD"));
        assertFalse(RearProximityProbe.matchesProximityName("HVAC_FUNC_TEMP"));
    }

    @Test
    public void placeholderFilterRecognizesSentinelValues() {
        assertTrue(RearProximityProbe.isPlaceholderValue(null));
        assertTrue(RearProximityProbe.isPlaceholderValue(-1));
        assertTrue(RearProximityProbe.isPlaceholderValue(255));
        assertTrue(RearProximityProbe.isPlaceholderValue(254));
        assertFalse(RearProximityProbe.isPlaceholderValue(0));
        assertFalse(RearProximityProbe.isPlaceholderValue(45));
    }

    @Test
    public void collectHandlesMissingEcarxGracefullyOnJvm() {
        String out = RearProximityProbe.collect(null, null);
        assertTrue(out.contains("ECARX classes available: 0/"));
        assertTrue(out.contains("setting_zeekr: skipped"));
    }

    @Test
    public void formatValueHandlesPrimitiveArrays() {
        assertTrue(RearProximityProbe.formatValue(new int[]{1, 2, 3}).equals("[1, 2, 3]"));
        assertTrue(RearProximityProbe.formatValue(new float[]{0.4f, 0.8f}).contains("0.4"));
        assertTrue(RearProximityProbe.formatValue(null).equals("null"));
    }
}
