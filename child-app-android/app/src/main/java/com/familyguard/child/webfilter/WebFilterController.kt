package com.familyguard.child.webfilter

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.familyguard.child.policy.Policy

/**
 * Starts/stops the on-device DNS web filter to match the active policy.
 *
 *   web_filter_level:
 *     off      -> VPN filter stopped
 *     moderate -> family-safe resolver (adult + malware blocked, SafeSearch forced)
 *     strict   -> family-safe resolver + a built-in adult-domain denylist
 *   rules.blockedDomains -> always applied in addition (parent's custom blocks)
 *
 * The VPN needs a one-time user consent (VpnService.prepare). That consent is
 * collected in PermissionsActivity; after that this controller can start/stop the
 * filter silently as the policy changes.
 */
object WebFilterController {

    /** True if the user has not yet granted VPN consent (so we must ask via an Activity). */
    fun needsConsent(context: Context): Boolean = VpnService.prepare(context) != null

    /** Intent to show the system VPN-consent dialog (null if already granted). */
    fun consentIntent(context: Context): Intent? = VpnService.prepare(context)

    /** Reconcile the running filter with the policy. Safe to call repeatedly. */
    fun apply(context: Context, policy: Policy) {
        val level = policy.webFilterLevel.lowercase()
        if (level == "off" || level.isBlank()) {
            stop(context)
            return
        }

        val resolver = when (level) {
            "strict" -> WebFilterVpnService.RESOLVER_STRICT
            else -> WebFilterVpnService.RESOLVER_MODERATE
        }
        val blocked = HashSet<String>()
        blocked.addAll(policy.blockedDomains.map { it.lowercase().removePrefix("www.") })
        if (level == "strict") blocked.addAll(STRICT_DENYLIST)

        WebFilterVpnService.config = WebFilterVpnService.WebFilterConfig(resolver, blocked)

        // Only start silently if consent was already granted. If not, the next time
        // the child opens the app, PermissionsActivity prompts for it.
        if (!needsConsent(context)) {
            val svc = Intent(context, WebFilterVpnService::class.java)
            // Our caller (the foreground service / a resumed activity) is allowed to start
            // this; guarded in case we're called from a background context.
            runCatching { context.startService(svc) }
        }
    }

    fun stop(context: Context) {
        val svc = Intent(context, WebFilterVpnService::class.java)
            .setAction(WebFilterVpnService.ACTION_STOP)
        runCatching { context.startService(svc) }
    }

    /**
     * A small, conservative built-in denylist used only in "strict" mode, on top of
     * the family-safe resolver. This is a seed list, not a comprehensive filter — the
     * resolver does the category blocking; this just hard-blocks a few obvious ones
     * and common bypass tools. Extend via the parent's custom blocked-domains list.
     */
    private val STRICT_DENYLIST = setOf(
        "pornhub.com", "xvideos.com", "xnxx.com", "xhamster.com", "redtube.com",
        "youporn.com", "onlyfans.com", "chaturbate.com", "stripchat.com",
        // common filter-bypass proxies / unblockers
        "hidemyass.com", "proxysite.com", "croxyproxy.com", "hide.me", "kproxy.com",
    )
}
