package tserver.headless.official115

import java.lang.reflect.Modifier

/** PC 1.15 ad.g(c) writes packet 161 using ad.ab() -> l.bQ.networkServerId.
 * Client ad.Z() derives its fingerprint from networkClientId + the received server UUID (ad.S).
 * Only the deployment-owned namespace is copied here; never rewrite client IDs or save preferences. */
internal object Official115ServerNamespace {
    fun requireValid(value: String?) {
        require(value == null || (value.isNotBlank() && value.length <= 128 && value.none { it.isISOControl() })) {
            "serverNamespace must be nonblank, at most 128 characters, and contain no control characters"
        }
    }

    fun apply(settings: Any, value: String?) {
        requireValid(value)
        if (value == null) return // Preserve stock persistence and random UUID generation when unconfigured.
        val field = settings.javaClass.getField("networkServerId")
        require(field.type == String::class.java && !Modifier.isStatic(field.modifiers) && !Modifier.isFinal(field.modifiers))
        field.set(settings, value)
        check(field.get(settings) == value) { "Official networkServerId did not retain serverNamespace" }
    }
}
