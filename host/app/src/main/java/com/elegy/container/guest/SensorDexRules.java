package com.elegy.container.guest;

import java.util.List;

final class SensorDexRules {
    static final String BRIDGE_CLASS = "com.elegy.container.guest.GuestSensorBridge";
    private static final String BRIDGE = "L" + BRIDGE_CLASS.replace('.', '/') + ";";
    private static final String MANAGER = "Landroid/hardware/SensorManager;";
    private static final String LISTENER = "Landroid/hardware/SensorEventListener;";
    private static final String SENSOR = "Landroid/hardware/Sensor;";
    private static final String HANDLER = "Landroid/os/Handler;";

    static final DexCallSiteRewriter REWRITER = new DexCallSiteRewriter(List.of(
            rule("registerListener", "Z", LISTENER, SENSOR, "I"),
            rule("registerListener", "Z", LISTENER, SENSOR, "I", "I"),
            rule("registerListener", "Z", LISTENER, SENSOR, "I", HANDLER),
            rule("registerListener", "Z", LISTENER, SENSOR, "I", "I", HANDLER),
            rule("unregisterListener", "V", LISTENER),
            rule("unregisterListener", "V", LISTENER, SENSOR)));

    private static DexCallSiteRewriter.Rule rule(String name, String result, String... parameters) {
        return new DexCallSiteRewriter.Rule(MANAGER, name, List.of(parameters), result, BRIDGE, name);
    }

    private SensorDexRules() {}
}
