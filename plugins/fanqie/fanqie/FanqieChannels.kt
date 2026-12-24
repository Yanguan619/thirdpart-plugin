package com.dsh.vbz.plugin.fanqie

/**
 * 番茄听书/短剧/漫剧/漫画四频道。
 *
 * 2026-12-23 原生实现：走番茄官方匿名接口 + 设备端公开 H5 协议签名（不携带登录态/Cookie），
 * 分别注册为 `fanqie_audio` / `fanqie_short_drama` / `fanqie_motion_comic` / `fanqie_comic`
 * 来源，复用通用搜索/详情/目录/原生阅读与播放页面；不使用 WebView 做阅读、播放或预览。
 * 原生仅覆盖匿名公开/免费章节；加密音频/视频流目前明确报不支持，等待接入 CENC 解密播放。
 */
enum class FanqieChannel(val key: String) {
    AUDIO("audio"),
    SHORT_DRAMA("short_drama"),
    MOTION_COMIC("motion_comic"),
    COMIC("comic");
}
