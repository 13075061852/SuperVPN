# SuperVPN Android

独立的安卓客户端，与 `electron/` 下的 Windows 端互不影响。共享同一套节点链接与订阅格式，但不读取、不修改电脑端的配置。

- 语言/UI：Kotlin + Jetpack Compose（紫色主题、12dp 间距、10dp 圆角、矢量图标）
- 内核：sing-box v1.12.14 通过官方 `libbox`（gomobile 绑定）在进程内运行
- 接管方式：Android `VpnService`（TUN 全局接管），前台服务常驻通知
- 包名：`app.supervpn.android`，minSdk 26 / targetSdk 35，ABI：arm64-v8a、armeabi-v7a

## Android 0.3.6

- 在后台读取和解密配置并初始化默认规则。载入中不会连接或保存空数据，读取失败时继续禁写。
- 大型节点库通过 Rust 批量读写节点 JSON。磁盘格式仍为 v2，Android Keystore 加密和 AtomicFile 写入不变。小型数据、旧格式、超出原生处理范围或原生库不可用时使用 Kotlin 实现。
- 订阅刷新复用已序列化的出站配置，节点快照中的出站对象不得原地修改。构建隧道时始终使用副本。保持原有 sing-box 版本、协议选项、分流和证书策略。
- Release 开启 R8 及资源精简，压缩原生库并保留 JNI 与 gomobile 接口。安装时会解压原生库，APK 大小不能代表安装后占用。默认包含两种 ARM 架构，单架构安装包只适用对应设备。

## Android 0.3.5

- 首页保留紫色连接卡片，集中展示代理模式、分流和网络设置。节点列表突出地区、延迟与收藏，订阅卡片并排显示剩余流量和到期日。
- 工具页可直接切换主题。测速、分流、网络设置和日志页面适配小屏、大字及横屏，导航、筛选和按压操作加入过渡动画。
- 修复首页快捷入口打开上次访问的子页、快速连点误触下一页开关，以及切页后立即返回时旧页面拦截返回的问题。

## Android 0.3.4

- 节点、网站分流、应用分流和日志的搜索、筛选和操作区固定在列表上方。首页、订阅、工具和网络设置保留固定标题。网络测速滚到排行榜后，批量测速按钮保持可见。短横屏会合并控件行，极小高度下可单独滚动工具区。
- 已连接时，VPN 服务比较本次实际使用的配置和新设置。连续修改会合并，停止修改 750 毫秒后自动应用。确认切换节点后只等待 100 毫秒。改回原值或断开都会取消待处理的重连。
- 收藏、排序、别名、主题、未启用规则、套餐信息等变化不会重连。全局和直连模式下修改的网站规则会等到切回规则模式再应用。出站模式能由内核直接切换并确认时，保留当前连接。
- 自动重连前会检查应用名单和新配置。仅限选中的名单没有可用应用，或内核校验未通过时，当前连接保持运行。通过配置校验不代表节点一定可达。

## Android 0.3.3

- 「全部更新」同时下载多条订阅，最多并行 8 条。每条成功后单独保存，失败项保留原数据并支持重试。点停止可取消尚未保存的更新。
- 进度圈和完成图标使用原菜单的位置，不再插入更新状态行、节点数量或成功横幅。点击卡片查看节点，点右上角菜单可单独更新。首页保留实时流量和网络测速，已去除网络检测卡片。
- 首次手动导入 HTTPS 订阅时优先使用系统验证。遇到自签证书时，应用检查地址、有效期与自签名，并在成功导入后自动记住该订阅的指纹。首次连接没有人工指纹核验，请使用可信网络。已记住的证书发生变化时不会自动替换。若服务商已改用系统可信证书，可在订阅菜单清除证书信任后再更新。

## Android 0.3.2

覆盖安装后重新连接即可使用新的解析方式，原有节点、应用名单和分流选择会保留。

- 默认启用「由节点解析代理域名」。走代理的地址查询使用短时虚拟地址，连接时把原域名交给节点。浏览器的 HTTPS/SVCB 记录返回空应答，以免真实地址提示绕过映射。依赖这些记录或真实 IP 的应用可在网络设置中关闭此项，恢复加密 DNS。直连域名仍使用直连解析。
- 建立隧道时只检查实际联网的网卡。若当前网络缺少公网 IPv6 地址或默认路由，本次使用 IPv4。切换网络后重新连接可重新判定地址类型。
- 首页显示本次生效的应用范围。若只接管部分应用，可点开名单检查浏览器，或点「改为全部」并确认。调整后仍保留已选名单。

## Android 0.3.1

覆盖安装后可直接更新现有订阅，无需删除和重新添加。

- **订阅卡片**。点击卡片直接查看节点。右上角的三点菜单包含更新时间、单独更新、重命名和删除。页面顶部可以更新全部订阅。只有服务商提供了完整配额和用量时才显示进度条。
- **套餐信息**。支持响应头、订阅注释、Base64 链接及 Clash YAML 中的剩余流量、到期日和重置提示。信息不完整时会用兼容请求补查，保留首次响应的真实节点。旧版存为节点的套餐说明在载入时提取。刷新未返回的上次记录会单独标注。
- **恢复连接**。若「仅限选中」没有可用应用，点击连接可以直接选择应用或明确确认「使用全部应用并连接」。仅浏览选择列表不会写入空名单。VPN 服务在建隧道前再次检查应用。

- **首页**。首次使用时可粘贴链接或选择本地文件，确认后才导入。已有节点时可连接、断开、查看当前线路或切换出站模式。首次连接再请求通知和 VPN 授权。连接状态取自服务，模式切换未获内核确认时自动重连。显示会话累计流量和最近 30 秒速率，流量源中断时显示等待状态。
- **节点**。可以按来源和收藏分组，结合名称、协议、地区或地址搜索，单列与双列布局可切换。支持单节点和批量 TCP 延迟检测、取消、排序、显示隐藏项与定位当前节点。当前连接的 HTTP 往返延迟单独显示，不混入 TCP 排名。
- **订阅**。支持 HTTPS 订阅、Base64、Clash YAML 与多行代理链接。可读取服务端提供的流量配额与到期时间，单独或批量更新，失败可重试。再次导入相同 URL 会更新原订阅。刷新时优先按连接参数匹配，保留能明确对应的收藏、别名和选择。文件导入只解析本地节点，不自动打开文件中的 URL。上限为 2 MB、2000 个节点。
- **工具**。下载测速支持 5、10、25 MB。网站分流可搜索、预览域名命中、编辑与启停，按应用分流支持全部、绕过所选和仅代理所选。使用「仅代理所选」必须至少有一个有效应用。运行日志支持暂停、筛选、搜索、复制所示内容。主题支持跟随系统、深色和浅色。
- **兼容性**。保留包名、签名与本地加密数据格式。订阅下载不受节点证书开关影响。新安装默认关闭「允许节点跳过证书验证」，升级时保留原有配置。

支持 VLESS、Trojan、Shadowsocks、AnyTLS、Hysteria2、SOCKS5 和 HTTP/HTTPS 节点。暂不支持 VMess、ECH、自定义 sing-box JSON 和自动更新。

## 构建

需要 JDK 17、Android SDK（platform 35、build-tools 34.0.0）、Android NDK 28.0.13004108、Rust stable 1.87+ 和仓库中的 Gradle Wrapper。重新生成内核时还需要 Go 1.23+。使用 rustup 时运行 `rustup target add aarch64-linux-android armv7-linux-androideabi`。确保 cargo 在 PATH 中，并将 ANDROID_NDK_HOME 指向对应 NDK，或使用 SDK 自带的 ndk 目录。

1. 生成内核 AAR（`libbox.aar` 不提交仓库，约 23 MB）：

```powershell
$env:ANDROID_HOME = '<sdk>'
$env:ANDROID_NDK_HOME = '<sdk>\ndk\28.0.13004108'
$env:JAVA_HOME = '<jdk17>'
git clone --depth 1 --branch v1.12.14 https://github.com/SagerNet/sing-box.git sb
cd sb
go install github.com/sagernet/gomobile/cmd/gomobile@latest
go install github.com/sagernet/gomobile/cmd/gobind@latest
go run github.com/sagernet/gomobile/cmd/gomobile init
gomobile bind -target=android/arm64,android/arm -androidapi 26 -javapkg=io.nekohasekai -libname=box `
  -trimpath -buildvcs=false -ldflags "-X github.com/sagernet/sing-box/constant.Version=v1.12.14 -s -w -buildid= -checklinkname=0" `
  -tags with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,with_conntrack ./experimental/libbox
copy libbox.aar <repo>\android\app\libs\libbox.aar
```

2. 配置签名（`keystore.properties` 与 `.jks` 都已被 `.gitignore` 忽略，请单独备份；丢失后无法覆盖安装升级）：

```
storeFile=keystore/supervpn-release.jks
storePassword=...
keyAlias=supervpn
keyPassword=...
```

生成密钥：

```powershell
keytool -genkeypair -v -keystore android/keystore/supervpn-release.jks -storetype PKCS12 `
  -alias supervpn -keyalg RSA -keysize 2048 -validity 10950
```

3. 构建与验证：

```powershell
cd android
cargo test --locked --release --manifest-path native/Cargo.toml
cargo build --locked --release --manifest-path native/Cargo.toml
$target = if ($env:CARGO_TARGET_DIR) { $env:CARGO_TARGET_DIR } else { "$PWD/native/target" }
.\gradlew.bat "-Psupervpn.hostJni=$target/release" :app:testReleaseUnitTest :app:lintRelease
# 下面按需选择一种架构构建。Gradle 会调用 cargo 交叉编译相应的 JNI 库。
.\gradlew.bat "-Psupervpn.abi=arm64-v8a" :app:assembleRelease  # 仅 ARM64
.\gradlew.bat :app:assembleRelease  # 已获本地打包授权时运行，生成 app/build/outputs/apk/release/app-release.apk
```

构建后核对 APK 签名、包名、版本号、CPU 架构及对齐。覆盖安装时核对与旧包的签名一致，版本号递增。校验成功后再将新版复制到 `output/android/`，只保留最新版 APK。

## 结构

```
app/src/main/java/app/supervpn/android/
  data/     节点与订阅模型、链接解析、订阅下载、sing-box 配置生成、加密存储、UI 状态
  core/     libbox 平台接口实现（AndroidPlatform）与迭代器
  service/  SuperVpnService（VpnService + 前台通知 + 内核生命周期）
  ui/       首页、节点、订阅、工具和复用组件
  MainActivity.kt  权限、主导航和服务入口
```

## 已知限制与注意事项

- 链接加密与桌面端一样依赖内核：`libbox` 以 GPL-3.0-or-later 链接进本应用，因此该 APK 的分发需遵守 GPL（sing-box 许可证随 Releases 一并提供）。
- 本地 UI 验收使用离线 Robolectric 与合成数据。系统授权、真实线路、实际分流、后台存活及续航仍需真机测试。
- 「隧道已连接」指 VpnService 与内核已成功启动。浏览器是否能访问目标网站仍需实际打开网页确认。流量统计暂停不代表 VPN 隧道已断开。
- 仅有 arm64 / arm32，未包含 x86（模拟器）。
- 安卓版本不提供系统代理模式，也不做桌面的程序分流（`.exe` 规则在此无意义）。
