package zed.rainxch.core.data.mirror

import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.mirror.TrafficKind

// Mirror: bundled fallback list, refreshed 2026-12-26. Dead lines ghfast.top,
// github.moeyy.xyz, ghps.cc and gh.api.99988866.xyz were removed after the
// user device showed them unavailable; replacements were probe checked.
object BundledMirrors {
    private val FULL_PROXY_KINDS = setOf(TrafficKind.RELEASE_ASSET, TrafficKind.RAW_FILE)
    private val RAW_FILE_ONLY = setOf(TrafficKind.RAW_FILE)

    val ALL: List<MirrorConfig> =
        listOf(
            entry(
                id = "direct",
                name = "Direct GitHub",
                template = null,
                type = MirrorType.OFFICIAL,
            ),
            entry(
                id = "fastly_jsdelivr",
                name = "fastly.jsdelivr.net",
                template = "https://fastly.jsdelivr.net/gh/{owner}/{repo}@{ref}/{path}",
                type = MirrorType.COMMUNITY,
                trafficKinds = RAW_FILE_ONLY,
            ),
            entry(
                id = "gh_proxy_com",
                name = "gh-proxy.com",
                template = "https://gh-proxy.com/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "api_gitproxy_dev",
                name = "api.gitproxy.dev",
                template = "https://api.gitproxy.dev/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "gh_idayer_com",
                name = "gh.idayer.com",
                template = "https://gh.idayer.com/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "fastgit_cc",
                name = "fastgit.cc",
                template = "https://fastgit.cc/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "gh_proxy_org",
                name = "gh-proxy.org",
                template = "https://gh-proxy.org/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "tvv_tw",
                name = "tvv.tw",
                template = "https://tvv.tw/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "github_ednovas_xyz",
                name = "github.ednovas.xyz",
                template = "https://github.ednovas.xyz/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "xsadwsd_kdns_fr",
                name = "xsadwsd.kdns.fr",
                template = "https://xsadwsd.kdns.fr/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "ghproxy_net",
                name = "ghproxy.net",
                template = "https://ghproxy.net/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "ghproxy_icu",
                name = "ghproxy.icu",
                template = "https://ghproxy.icu/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "cdn_gh_proxy_org",
                name = "cdn.gh-proxy.org",
                template = "https://cdn.gh-proxy.org/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "ghproxy_monkeyray_net",
                name = "ghproxy.monkeyray.net",
                template = "https://ghproxy.monkeyray.net/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "ghproxy_felicity_land",
                name = "ghproxy.felicity.land",
                template = "https://ghproxy.felicity.land/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "cdn_gh_proxy_com",
                name = "cdn.gh-proxy.com",
                template = "https://cdn.gh-proxy.com/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "gh_monlor_com",
                name = "gh.monlor.com",
                template = "https://gh.monlor.com/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "ghfile_geekertao_top",
                name = "ghfile.geekertao.top",
                template = "https://ghfile.geekertao.top/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "ghproxy_cxkpro_top",
                name = "ghproxy.cxkpro.top",
                template = "https://ghproxy.cxkpro.top/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "ghproxy_vip",
                name = "ghproxy.vip",
                template = "https://ghproxy.vip/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "git_yylx_win",
                name = "git.yylx.win",
                template = "https://git.yylx.win/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "cors_isteed_cc",
                name = "cors.isteed.cc",
                template = "https://cors.isteed.cc/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "cdn_crashmc_com",
                name = "cdn.crashmc.com",
                template = "https://cdn.crashmc.com/{url}",
                type = MirrorType.COMMUNITY,
            ),
            entry(
                id = "gitfast_netlify",
                name = "gitfast.netlify.app",
                template = "https://gitfast.netlify.app/api/{url}",
                type = MirrorType.COMMUNITY,
                autoEligible = false,
            ),
        )

    private fun entry(
        id: String,
        name: String,
        template: String?,
        type: MirrorType,
        trafficKinds: Set<TrafficKind> = FULL_PROXY_KINDS,
        autoEligible: Boolean = true,
    ) = MirrorConfig(
        id = id,
        name = name,
        urlTemplate = template,
        type = type,
        status = MirrorStatus.UNKNOWN,
        latencyMs = null,
        lastCheckedAt = null,
        trafficKinds = trafficKinds,
        autoEligible = autoEligible,
    )
}
