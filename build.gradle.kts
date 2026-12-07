plugins {
    id("com.gtnewhorizons.gtnhconvention")
}

val modId: String by project

tasks.processResources {
    from("guidenh") {
        into("assets/${modId}/guidenh")
    }
}

// The GT++ bundle reads Thermal fluids in preInit, but omits this load-order edge.
// Use Forge's development config instead of patching either external mod or registering fake fluids.
tasks.withType<JavaExec>().matching { it.name.matches(Regex("run(Client|Server)(17|21|25)?")) }.configureEach {
    if (name.startsWith("runClient")) {
        systemProperty("neoecoae.devGenerator", "true")
        systemProperty("guideme.${modId}.guidenh.sources", file("guidenh").absolutePath)
        systemProperty("guideme.${modId}.guidenh.sourcesNamespace", modId)
    }
}
