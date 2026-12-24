// WhereverCode Agent — Android
//
// 网关一包模块 B 离线规则数据集（2026-12-24 round2 返修）。
//
// 来源：v2fly/domain-list-community（geosite 数据集）
//   https://github.com/v2fly/domain-list-community
// 版本：master @ 2bf8665122405d576138a21d3c7d98858850b3ef
//       （2026-12-24 实读仓首页 current commit）
// 许可：MIT License，Copyright (c) 2018-2019 V2Ray 及
//       domain-list-community 贡献者；再分发保留本出处与许可
//       说明。MIT 全文见上游仓库 LICENSE。
// 抽取范围（体积可控子集，非全量 geosite）：
//   - adBlockSuffixes = 上游 data/category-ads 文件的直接条目
//     （domain: 后缀语义；不含 include:xxx @ads 的展开集，
//     不含 full:logs.ads.vungle.com 一条精确条目，避免后缀
//     过匹配）。与 GatewayRules 内项目种子广告表合并去重使用。
//   - 国内直连/国外节点仍为 GatewayRules 内项目种子表 +
//     .cn 后缀规则；上游全量 geosite:cn / geolocation-!cn /
//     category-ads-all 未内嵌：全量 dlc 数据包约 340KB 压缩、
//     安装约 2.4MiB（Arch 包 v2ray-domain-list-community
//     20261223125516-1 实读），是否整包内嵌或构建时 provision
//     待 Funk 体积裁定，未裁定前不冒充全量覆盖；覆盖不到的
//     国内域名走 NODE 安全侧，用户可用自定义规则补。
// 体积核算：embeddedEntryCount / embeddedBytes 由本文件清单
//   运行时计算（条目数与域名文本字节数），单测钉住下限与
//   清单字段，更新数据集时同步改上游 commit 与抽取说明。
// 更新方式：按上游 data/category-ads 直接条目重新抽取、
//   去重排序后替换 adBlockSuffixes，并更新版本行；禁止把
//   未核许可的第三方清单混入本文件。
// iOS 无 B2 网关（TUN 需付费 NE），本数据仅安卓使用。

package wherevercode.agent.core.gateway

object GatewayRuleData {

    const val SOURCE = "v2fly/domain-list-community"
    const val SOURCE_URL = "https://github.com/v2fly/domain-list-community"
    const val UPSTREAM_COMMIT = "2bf8665122405d576138a21d3c7d98858850b3ef"
    const val SNAPSHOT_DATE = "2026-12-24"
    const val LICENSE = "MIT"
    const val EXTRACTION =
        "data/category-ads 直接条目（不含 include @ads 展开集与 full: 精确条目）"

    /** 上游 category-ads 直接条目（后缀语义，离线内嵌）。 */
    val adBlockSuffixes: List<String> = listOf(
        "51y5.net", "a.adtng.com", "aaxads.com", "ad-srv.net",
        "ad.wang502.com", "adbutter.net", "ads.huan.tv",
        "ads.huantest.com", "ads.trafficjunky.net", "ads.wteam.xyz",
        "adtechus.com", "adtrue.com", "adxprtz.com", "cdn.banclip.com",
        "cfts1tifqr.com", "contentabc.com", "cretgate.com",
        "decide.mixpanel.com", "emogi.com", "ero-advertising.com",
        "eroadvertising.com", "evt.mxplay.com", "exoclick.com",
        "exosrv.com", "go2.global", "gozendata.com", "gz-data.com",
        "gzads.com", "img-bss.csdn.net", "imglnkc.com", "imglnkd.com",
        "inner-active.mobi", "innovid.com", "jads.co", "jl3.yjaxa.top",
        "js-agent.newrelic.com", "juicyads.com", "kepler-37b.com",
        "leanplum.com", "lqc006.com", "moat.com", "moatads.com",
        "mobwithad.com", "mopub.com", "onesignal.com", "realsrv.com",
        "s4yxaqyq95.com", "shhs-ydd8x2.yjrmss.cn", "ssp.api.tappx.com",
        "static.hotjar.com", "static.javhd.com",
        "tm-banners.gamingadult.com", "trafficfactory.biz",
        "tsyndicate.com", "uberads.com", "wwads.cn",
        "ad.12306.cn", "hubcloud.com.cn", "beizi.biz",
        "click.ali213.net", "pbmp.ali213.net", "applovin.com",
        "applvn.com", "appsflyersdk.com", "mlog.hiido.com",
        "ylog.hiido.com", "ad.hpplay.cn", "adc.hpplay.cn",
        "adeng.hpplay.cn", "toboads.com", "analytics-data.io",
        "atom-data.io", "ironbeast.io", "advapi.joyplus.tv",
        "advapikj.joyplus.tv", "g1.tagtic.cn", "xy-log.tagtic.cn",
        "telecome.cn", "unioncom.cc", "yfanads.cn", "yfanads.com",
        "shuzilm.cn", "china-caa.org", "cnaa123.com", "chinaciaf.org",
        "iabchina.cn", "zxid-api.mobileservice.cn",
        "zxid-m.mobileservice.cn", "ipinyou.com", "ipinyou.com.cn",
        "optaim.com", "reachmax.cn", "reyun.com",
        "static.sensorsdata.cn", "zhugeapi.com", "zhugeapi.net",
        "zhugeio.com", "kuyun.com", "atrace.chelaile.net.cn",
        "logs.chelaile.net.cn", "analytics.umetrip.com",
        "sensors.umetrip.com.cn", "pub.network",
    )

    /** 内嵌条目数（体积核算，单测钉下限防清单被误删）。 */
    val embeddedEntryCount: Int get() = adBlockSuffixes.size

    /** 内嵌域名文本字节数（UTF-8，含分隔符估算包体积增量）。 */
    val embeddedBytes: Int
        get() = adBlockSuffixes.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 }

    fun manifestSummary(): String =
        "数据集 $SOURCE@$UPSTREAM_COMMIT（$SNAPSHOT_DATE，$LICENSE）" +
            "抽取：$EXTRACTION；内嵌 $embeddedEntryCount 条/" +
            "约 $embeddedBytes 字节；非全量 geosite，全量包体积" +
            "待 Funk 裁定"
}
