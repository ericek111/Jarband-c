package eu.lixko.jarband.dsp.vdl2;

/** Per-channel demodulator counters, sampled and reset by the status reporter. */
record Vdl2DemodStats(long syncs, long symbols, float framePowerDbfs, float noiseFloorDbfs,
                      float searchPowerDbfs, float ppmError, float lastSyncError,
                      float bestSyncError, String headerSymbols) {

    float snrDb() {
        return framePowerDbfs - noiseFloorDbfs;
    }

    float searchSnrDb() {
        return searchPowerDbfs - noiseFloorDbfs;
    }
}
