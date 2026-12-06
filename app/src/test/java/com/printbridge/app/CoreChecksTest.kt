package com.printbridge.app

import org.junit.Test

/** JUnit entry points for `./gradlew test`. The checks themselves live in CoreChecks. */
class CoreChecksTest {
    @Test fun pwgRoundTrip() = CoreChecks.pwgRoundTrip()
    @Test fun urfRoundTrip() = CoreChecks.urfRoundTrip()
    @Test fun pclStructure() = CoreChecks.pclStructure()
    @Test fun escPosStructure() = CoreChecks.escPosStructure()
    @Test fun postScript() = CoreChecks.postScript()
    @Test fun ippCodec() = CoreChecks.ippCodec()
    @Test fun layoutMath() = CoreChecks.layoutMath()
    @Test fun driverMatching() = CoreChecks.driverMatching()
    @Test fun converters() = CoreChecks.converters()
}
