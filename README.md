# SuperVPN

简洁的 Windows 10/11 x64 系统代理客户端。当前源码使用 Tauri 2 + Rust + React + sing-box 1.12.14，Windows 端使用系统 WebView2 运行时，浅紫色界面，无需开发服务器即可运行安装版。

手动从 0.6.8 升级到 0.6.9 时，请先断开连接并从系统托盘退出旧版，再运行安装包。新版首次启动时会从 `%APPDATA%\SuperVPN` 导入节点、订阅、分流规则和偏好，并保留旧版配置。

[下载安装包](https://github.com/13075061852/SuperVPN/releases/latest) · [发布记录](https://github.com/13075061852/SuperVPN/releases)

## 安装与使用

1. 从 Releases 下载 `SuperVPN-Setup-版本号.exe`，按中文安装向导选择安装位置。
2. 在「节点导入」粘贴 HTTPS 订阅地址或独立节点链接，每行一条。可混合粘贴，客户端会自动识别。有路径或查询参数的 HTTPS 地址按订阅处理，只有服务器地址和可选端口的链接按代理节点处理。
3. 在「线路选择」选择节点，在仪表盘连接。

安装版和开发版的配置目录相互独立。首次从开发版改用安装版时，需要在安装版导入节点；安装版后续升级保留原有配置，不覆盖节点、订阅和偏好。关闭窗口默认驻留托盘；正常退出请使用托盘菜单。

安装包暂未代码签名，Windows SmartScreen 可能提示未知发布者，请只从本仓库 Releases 下载。

## 自动更新

从 **0.6.0 安装版**开始支持：

- 安装版启动后立即自动检查更新，运行期间每分钟检查一次；左侧栏底部平时仅显示「检查更新」；手动检查时显示「检查中」，没有新版则在按钮内提示「已是最新版本」3 秒后恢复，有新版自动下载并显示真实进度，完成后显示安装入口，不再放在设置页面。检查请求合并，下载中或已下载待安装时不重复检查和下载；下载完成后提示安装，仍须点击确认，普通退出不自动安装。开发模式和浏览器预览不检查或下载更新。
- 从本仓库的公开 GitHub Releases 获取版本，发现新稳定版本后自动下载。
- 下载完成后显示「安装更新 / 稍后」，不会自动退出，普通退出也不会偷偷安装。
- 只有点击「安装更新」后才重新核对安装文件 SHA-512、停止测试、恢复系统代理并关闭客户端，进入可见的中文安装向导，不使用静默安装。
- 校验失败不执行安装；代理恢复失败不继续退出安装。已有节点和设置保留。

旧的 0.5.x 或更早版本没有自动更新功能，首次需手动安装 0.6.0。开发模式不发起自动更新。更新源中不存放订阅或节点配置，客户端不包含 GitHub Token。

### 后续发布

更新代码后，**同步递增 `package.json`、`package-lock.json`、`src-tauri/Cargo.toml`、`src-tauri/Cargo.lock` 和界面预览版本**再推送 `main`：

```powershell
npm version patch --no-git-tag-version
# 同步 Cargo.toml 和 src/bridge.js 后刷新当前 crate 的锁文件版本
cargo metadata --manifest-path src-tauri/Cargo.toml --format-version 1 | Out-Null
npm test
npm run build
npm run native:test
git add <本次修改的文件>
git commit -m "Release next version"
git push origin main
```

GitHub Actions 会检查该版本是否已经发布。新版本通过测试、打包和完整性验证后，自动创建 Release，上传安装包、`latest.yml`、`.blockmap` 及对应内核源码。客户端随后能检测并下载。只改代码而不升级版本，或者构建失败，不会发布更新；已发布版本不覆盖。

## 功能

- 独立订阅与节点来源；不同账号不会按名称或服务器合并。查看来源不切换当前连接。
- 连接中可编辑节点。默认保存当前节点的新连接参数后立即重连。改名或编辑其他节点时保持当前连接。
- 规则 / 全局 / 直连模式可在连接期间切换，对新连接生效，不重启当前内核。
- 从 0.6.1 起，启动时自动将旧配置中的 TUN 接管模式迁移为系统代理并保存，保留节点、订阅、规则和其他设置；后台也拒绝再次选择 TUN，无需管理员权限。
- 当前界面仅提供系统代理。它只影响遵循 Windows 代理设置的应用，不能强制接管所有程序，也不是全系统断网保护。“全局”指进入本地代理的流量全走代理。
- 分流控制只读识别运行程序、开始菜单和已注册应用，支持搜索、运行中 / 已配置筛选。相同 exe 名称共用规则。连接中编辑后按自动重连设置生效。全局或直连模式不应用程序规则。
- 实时网速曲线、节点测速盘、真实出口 IP / 地区和内网 IP。不编造速率、IP、延迟或套餐额度。
- 订阅用量优先取服务商的 `subscription-userinfo`；缺失总额度就显示未知，不从套餐名称猜测。
- 启动后自动连接上次选择的节点，可关闭；每个窗口只尝试一次，刷新或手动断开后不循环重连。
- 关闭到托盘、开机自启、窗口置顶。默认 860 × 700，最小 800 × 640，最大 1000 × 900；小屏以显示器可用区域为限。

### 更改设置后自动重连

「设置 → 启动与后台 → 更改设置后自动重连」默认开启，独立于「启动后自动连接」。连接中修改网站或程序分流、局域网直连、本地端口时，客户端在最后一次保存 650 毫秒后合并应用。改回原配置、手动断开或退出会取消等待中的重连。关闭开关后可在窗口顶部点击「立即重连」，也可以等下次连接时生效。启用终端代理期间需先恢复终端代理才能修改端口。

重连前校验新配置、检查变更的端口和系统代理归属。预检失败时保留原连接，切换后启动失败则尝试恢复原系统代理并提示重试。重连会短暂中断现有请求。端口和绕过规则相同时，重连前后均核对系统代理，省去恢复再设置的两次写入。窗口顶部显示当前步骤，日志记录本地连接耗时。远端线路可用性仍需实际请求验证。

### 网站分流

首次启动支持此功能的新版时，会为现有和新配置补入国内主流网站的直连规则，覆盖百度、腾讯、微博、知乎、B 站、抖音、快手、淘宝、京东、美团、小红书、网易、WPS、飞书、钉钉、DeepSeek、豆包、国内 Coze 等，以及部分配套媒体域名。使用域名后缀匹配包含子域名，不将全部 `.cn`、海外同集团网站或所有未知网站自动设为直连。已有同域名或更上级的自定义规则保留；可修改、停用、删除预置项，重启不会重新补回。网站可能另用第三方域名，清单不保证覆盖所有资源。仅规则模式生效；启动迁移不切换模式，当前运行的旧后台不会自动加载或重连。

在「分流控制 → 网站」输入域名（也可粘贴 HTTP(S) 网址，仅读取域名），选择代理、直连或拦截。规则包含该域名和全部子域名，支持中文域名；不按 URL 路径或端口分流。同一域名重复添加会更新原规则，不产生多条冲突记录，可单独停用或删除，最多 1000 条。

规则模式下的优先级：更具体的网站域名 → 上级域名 → 程序规则 → 默认路径。直连网站的 DNS 使用直连解析；全局或直连模式不应用网站例外。未匹配网站不会被擅自改成直连。一个网站可能使用多个 API/CDN 域名，必要时分别添加；代理不会捕获绕过系统代理的应用请求。

连接中可新增、修改、停用或删除规则。只有实际网络配置变化才需要重连。改名、流量更新、无参数变化的订阅刷新及即时出站模式切换不会触发重连。网站规则与节点一并加密保存，升级保留。旧版本后台不支持连接中编辑时会明确禁用，用户下次正常启动新版后可用。

### 协议与订阅

支持 HTTP / HTTPS、SOCKS5、VLESS（TCP / WS / gRPC / HTTPUpgrade、TLS / Reality）、Trojan、Shadowsocks（不含插件）、AnyTLS、Hysteria2。

HTTPS 订阅支持明文、Base64 链接列表，以及 Clash YAML 中的 VLESS / Trojan 节点（TCP、WS、gRPC、HTTPUpgrade，TLS / Reality），上限 2 MB / 2000 条。仅提取节点参数，不导入远程规则或代理组；不兼容的协议与扩展明确计数，不静默丢弃连接参数。YAML 禁止重复键、不安全标签和过量别名展开。当前不支持 sing-box JSON、VMess、自定义 ECH DNS 扩展。不兼容记录不参与连接。更新同一订阅替换该来源节点，不跨来源混合。连接中可新增、编辑、更新、替换或移除订阅，包括当前连接所属的订阅。刷新后仍能匹配同一线路且连接参数有变化时，按自动重连开关处理。移除当前订阅或刷新后无法匹配原线路时，保留原连接，需手动选择新线路。仪表盘保留不含凭据的实际连接节点快照，不把下次选中的节点误报为已连接。浏览来源与当前连接独立判断；保存失败恢复原有订阅数据。

按用户授权，订阅下载使用独立、非持久的网络会话，自动兼容自签名或未知签发者的 HTTPS 证书，不再逐条确认；仍要求证书处于有效期内，且域名 / IP 与证书 SAN 匹配，不接受 HTTP 降级。这会降低订阅服务器的身份可信度，有被中间人篡改订阅的风险。此兼容仅用于订阅下载，不更改系统证书库，不影响网站、测速或软件更新的严格 HTTPS 校验。

### 实测与测速

线路延迟：独立临时 sing-box，默认 32 路并发，先预热再测第二次验证证书的 HTTPS HEAD 请求。失败保留实际错误，不填零，不人为减去握手耗时。只测当前来源，不遍历其他订阅。

仪表盘测速：延迟 → 预热 → 4 路下载约 10 秒 → 4 路上传约 10 秒。测速盘随下载和上传的当前速率转动，每约 250ms 显示最近约 1 秒的速度，阶段结束后显示全程平均值。上传最终量须经服务端确认，未完成的传输不会伪报完整成功；说明放在悬停提示里。固定使用 `speed.cloudflare.com`，实际消耗订阅流量，每阶段另有 2 GiB 防失控上限。

这些测试使用独立端口和临时内核，不切换系统代理、不重启当前连接。目标 HTTPS 证书始终严格验证，支持停止，测速内核从标准输入接收配置。

## 安全与限制

- 节点密码、订阅 Token 和终端环境原值通过 Windows DPAPI 加密保存，不放入前端订阅详情、源码或更新元数据。
- 按节点链接显式的 `insecure=1` / `allowInsecure=1` / `true` 参数处理代理证书；没有标记则严格验证。跳过代理身份校验有中间人风险，不影响目标网站 HTTPS 的严格验证，不设置全局 `NODE_TLS_REJECT_UNAUTHORIZED=0`。
- 本地入站和控制接口仅监听回环地址，控制接口有随机认证。内核通过标准输入接收配置，请勿分享用户配置目录。
- 正常退出恢复此前的系统代理；异常退出在下次启动尝试恢复。强杀进程不能保证即时清理，请检查 Windows 手动代理和残留内核。
- 日志可能包含访问域名和本地程序路径；不要公开上传个人日志、订阅地址或配置文件。
- 订阅流量与到期信息在启动 5 秒后首次检查，每轮结束 15 分钟后再次检查，无需停留在来源页面；只更新套餐信息，不替换节点、不重连。忙碌或上一轮未完成时不叠加任务，失败保留上次数据。订阅节点列表仍需手动更新。
- 不提供系统服务或断网保护。进程分流及开机自启仍需结合目标 Windows 环境验收。

### 终端代理

设置开关仅更改当前用户 `HTTP_PROXY` / `HTTPS_PROXY`，不改机器级变量、`ALL_PROXY` 或 `NO_PROXY`。先加密备份原值、存在性和注册表类型，再写入；关闭时精确恢复。外部程序改动过的值不会静默覆盖。

重启终端后生效，不能修改已打开终端的环境。退出或断开不会自动删除持久环境变量；不再使用时通过开关恢复。

## 本地开发与构建

需要 Windows 10/11 x64、WebView2 Runtime、Node.js 22+、npm 及 Rust stable。建议使用 x64 MSVC 和 Visual Studio C++ 构建工具。GNU 工具链需配套 MinGW-w64。

`npm start`、`npm run native:build` 和 `npm run native:test` 优先从当前终端的 PATH 和 Cargo 用户目录查找工具链。也可以使用项目内的便携工具链，将完整的 x64 Windows GNU Rust 工具链放在 `output/tauri-tools/rust`，MinGW-w64 放在 `output/tauri-tools/mingw64`，各自保留 `bin` 子目录。启动脚本只为子进程配置路径，无需修改系统 PATH。便携模式默认使用 `output/tauri-tools/cargo` 缓存依赖、`output/tauri-target` 存放编译结果。首次运行需要编译依赖，请等待终端出现 `Running`。

桌面入口为 `src-tauri/src/main.rs`。窗口、托盘、系统集成、加密存储、网络请求、更新校验、进程和重连由 Rust 管理。原有 React 界面、动效和 IPC 方法保留。构建时 esbuild 将共用解析器和规则处理代码编进后端，由仅能执行固定代码的 QuickJS 上下文复用。订阅与节点数据作为 JSON 传入。运行时不启动 Node 或 Electron。

安装版首次启动从 `%APPDATA%\SuperVPN` 只读导入旧配置和允许迁移的偏好，将新配置独立保存到 `%APPDATA%\app.supervpn.desktop`。开发版仅读取旧开发目录 `SuperVPN Development`，写入 `app.supervpn.desktop.dev`。旧客户端持有配置锁或数据无法解析时中止导入。旧目录保留，之后两个版本的修改各自保存。请勿同时让两个版本管理系统代理。

```powershell
npm ci
npm run core:download   # 官方内核，固定 SHA-256 校验
npm run icons:build     # 原生透明 ICO、托盘图标
npm start              # 独立开发配置，不改变安装版数据
npm test
npm run build          # 仅前端资源
npm run native:test    # Rust 隔离测试，需要上一步的 dist
npm run native:build   # 只编译安装版程序，不启动、不创建安装包
npm run dist           # 临时目录构建并验证，release 只保留最新安装包
# CI 使用 npm run dist:ci，保留更新元数据供发布并运行 verify-release.mjs
```

前端支持热更新。后端改动需自行正常退出后重开。现有 Electron 源码保留用于回归对照，electron-builder 仅负责将已编译的原生目录交给 NSIS，安装目录不包含 Electron。发布流程沿用原更新源及 SHA-512 校验。

### 隔离性能对比

先准备本地内核并运行 `npm run build`，再在项目根目录运行下列命令。脚本仅使用新建的临时配置、只读系统查询和本地回环内核。实际 Windows 代理的写入和恢复由测试替身代替。

```powershell
cargo build --release --locked --manifest-path src-tauri/Cargo.toml --features qa
$target = if ($env:CARGO_TARGET_DIR) { $env:CARGO_TARGET_DIR } else { 'src-tauri/target' }
Copy-Item "$target/release/supervpn.exe" "$target/release/qa.exe"
node scripts/benchmark-window.cjs "$target/release/qa.exe"
node scripts/benchmark-window.cjs "$target/release/qa.exe" --reuse
node scripts/benchmark-legacy.cjs
cargo test --release --locked --manifest-path src-tauri/Cargo.toml --features qa benchmark_loopback -- --ignored --nocapture
cargo test --release --locked --manifest-path src-tauri/Cargo.toml --features qa readonly_windows_benchmark -- --nocapture
```

默认每次新建配置，`--reuse` 为两个版本分别复用各自预热时创建的临时空配置。再设置 `$env:SUPERVPN_BENCH_READONLY='1'` 并重复运行 `benchmark-legacy.cjs` 与 `benchmark_loopback`，可以在内存代理的基础上加入同端口重连时的两次真实只读检查。完成后移除该环境变量。运行中若真实代理快照变化，本次对照无效。

两个桌面入口使用同一份前端，计时从创建进程前到导航出现后的第 2 次动画帧回调。预热 1 次，交替采样各 7 次，使用中位数。首屏和内核是独立测量，不能相加当作实际联网耗时。基准脚本需要开发依赖中的 Electron 作为旧版对照。

本地 `npm run dist` 成功后自动清理旧版本安装包和本地构建中间文件，失败则保留原安装包；正在使用的 `win-unpacked` 不强行删除。GitHub 历史 Releases、`.blockmap` 和 `latest.yml` 不受本地清理影响。

`npm run dev` 是无网络接管权限的浏览器预览，不持久化凭据、不下载订阅。`npm run installer:assets` 可重建安装向导的品牌侧栏和页眉。

## 第三方许可

- [sing-box v1.12.14](https://github.com/SagerNet/sing-box/tree/v1.12.14)：GPL-3.0-or-later，使用未修改的官方二进制并作为独立进程运行。安装目录内附原始许可证及对应源码说明；Releases 同时提供对应版本源码归档。
- Tauri、WebView2、QuickJS、React、Vite 和 Rust 依赖请参阅各项目许可证。Electron 和 electron-builder 仅用于开发对照与构建。
- Lucide：ISC；国旗 `flag-icons`：MIT，声明位于应用 `licenses` 目录。
