plugins {
    id("buildlogic.java-conventions")
    id("io.papermc.paperweight.userdev")
}

java.toolchain.languageVersion = JavaLanguageVersion.of(25)

dependencies {
    api(project(":windfarer-api"))
    paperweight.paperDevBundle("26.4.1.build.+")
}

description = "Windfarer-v26_4_1"
