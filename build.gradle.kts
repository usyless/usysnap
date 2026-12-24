plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

extra.set("appVersionName", "1.0.0")
extra.set("appVersionCode", 1)

tasks.register("printAppVersion") {
    val vName = extra.get("appVersionName") as String
    val vCode = extra.get("appVersionCode") as Int
    doLast {
        println("VERSION_NAME=$vName")
        println("VERSION_CODE=$vCode")
    }
}
