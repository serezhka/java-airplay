package com.github.serezhka.airplay.app.mse;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MseAdtsHeaderTest {

    @Test
    void detectsSevenByteAdtsHeader() {
        byte[] frame = new byte[] {(byte) 0xFF, (byte) 0xF1, 0x50, 0x40, 0x00, 0x1F, (byte) 0xFC, 0x01};
        assertEquals(7, MsePlayer.adtsHeaderLength(frame, 0, frame.length));
    }

    @Test
    void leavesRawAccessUnitsAlone() {
        byte[] raw = new byte[] {0x21, 0x1A, 0x00, 0x01, 0x02, 0x03, 0x04};
        assertEquals(0, MsePlayer.adtsHeaderLength(raw, 0, raw.length));
    }
}
