// Fabric line for Minecraft 1.21.11. Mojang's own mappings, so the code matches the 26.x adapters,
// which run on the unobfuscated 26.x jars with the same names.
plugins {
    id("fabric-loom") version "1.17.12"
}

base {
    archivesName.set("playerdatasync-fabric")
}

dependencies {
    minecraft("com.mojang:minecraft:1.21.11")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.19.3")
    modImplementation("net.fabricmc.fabric-api:fabric-api:0.141.6+1.21.11")

    implementation(project(":api"))
    implementation(project(":common"))
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") {
        expand("version" to project.version)
    }
}
