plugins {
    java
    `maven-publish`
}

version = "${properties["masterVersion"]}-${properties["mcVersion"]}"

dependencies {
    compileOnly("io.netty:netty-all:4.2.19.Final")

    testImplementation("io.netty:netty-all:4.2.19.Final")
}

tasks.processResources {
    from(rootProject.file("LICENSE.txt")) {
        into("META-INF")
        rename { "MultiPaper-GPL-3.0.txt" }
    }
}

publishing {
    publications.create<MavenPublication>("maven") {
        artifact(tasks.jar)
    }
}
