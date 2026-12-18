# 订阅上传助手（Android）

原生 Android 工程（Java），不使用 WebView。通过手机当前网络请求上游订阅，比较候选 UA 的解析节点数量，选择节点最多的结果，并把节点与可读取的 subscription-userinfo 上传到已有 CF Worker。Workers 负责聚合已上传快照。

## 构建

复制整个 android 文件夹到你自己的 GitHub 仓库根目录。GitHub Actions 会在手动运行或推送 `v*` 标签时构建 arm64-v8a APK。

- Actions: 手动运行 `Build APK`
- Release: 推送标签，例如 `v1.0.0`
- 产物名：`订阅上传助手-1.0.0-arm64-v8a.apk`
- 首次安装的是 debug APK，供测试；未签名的发布 APK 不提供。

## 当前版本功能

- CF Worker 根地址、USERNAME 和 PASSWORD 登录。
- 会话 token 使用 Android Keystore AES-GCM 加密保存；密码只留在输入框内，不保存。
- 读取、添加、编辑前缀和订阅地址、删除手机来源。
- 手动单条及全部拉取；候选 UA 逐行填写，按解析成功节点数选择最多者。
- 支持常见 Mihomo YAML/JSON proxies、Base64 分享链接及 VLESS、VMess、Trojan、SS、AnyTLS、Hysteria2、TUIC URI 子集。
- 上传成功快照和浏览器/CORS不需要的流量头；流量卡片按1024倍率显示GB/TB。
- HTTP订阅允许明文传输；HTTPS重定向到HTTP会拒绝。TLS证书不自动跳过验证。

## 重要兼容点

CF Worker `/api/mobile/upload` 需要本轮会话里已经增加的手机上传API。请先部署最新的 `worker-mobile-edit-url.js`，否则 APK 会收到404。Worker 端不能改为 `MOBILE_RELAY`；本 App 为手动拉取上传，不需要该绑定。

上游要求复杂自定义请求头、服务商私有格式、SS插件或私有VMess/Mieru URI 时，当前转换器可能不兼容；APK会报告候选UA解析数量，解析不到节点时不覆盖现有CF快照。安卓网络请求不受浏览器CORS限制，但上游仍可能按手机出口、账号或UA拒绝响应。系统VPN/代理可能改变实际出口。

## 在本地构建

需要 JDK 17、Android SDK 35、Gradle 8.9：

```sh
gradle :app:assembleDebug
```

输出位于 `app/build/outputs/apk/debug/app-debug.apk`。

## 测试限制

当前工作环境没有 Android SDK / Gradle 运行环境，未实际编译、安装或实机验证 APK。请先通过 GitHub Actions 构建，再在自有 Android 设备测试并查看 Actions 日志。不要把机场密码提交到 GitHub 仓库。
