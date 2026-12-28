# GitHub App 安全性设置（替代共用 PAT）

服务端 GitHub 工具优先用 GitHub App：按仓库、按读写分别领取约 1 小时
有效的 installation token，自动续领。令牌泄露也只影响单个仓库、单个
模式、最多一小时。席位添加方式不变，席位不接触 GitHub 凭证。

## 机主建 App（只做一次，约 5 分钟）

1. GitHub 网页 → 头像 → Settings → Developer settings → GitHub Apps
   → New GitHub App。
2. 名称随便（如 `wherevercode-wherevercode`），Homepage URL 填仓库地址；
   Webhook 取消勾选 Active（不用）。
3. Repository permissions 只开这些，其余 No access：
   Contents / Pull requests / Issues / Actions = Read and write；
   Checks / Commit statuses / Metadata = Read-only。
   （注：细粒度 PAT 没有 Checks 权限，App 有，CI 检查从此能读。）
4. Where can this GitHub App be installed 选 Only on this account，
   Create GitHub App。
5. 记下页面上的 App ID；点 Generate a private key，下载 `.pem` 文件。
6. 左侧 Install App → Install → Only select repositories →
   只勾 `wherevercode-agent` 与 `wherevercode-v5-platform` → Install。
7. 安装后地址栏形如 `.../settings/installations/<数字>`，
   那个数字就是 Installation ID。

## 服务端配置（小米 12）

1. 把 `.pem` 放到 `~/wherevercode-platform/config/github-app.pem`，`chmod 600`。
   私钥只放服务端，不进仓库、不进聊天。
2. `~/wherevercode-platform/config/env` 加三行（值换成自己的）：

   ```
   V5_GITHUB_APP_ID=<App ID>
   V5_GITHUB_APP_INSTALLATION_ID=<Installation ID>
   V5_GITHUB_APP_PRIVATE_KEY_PATH=/data/data/com.termux/files/home/wherevercode-platform/config/github-app.pem
   ```

3. 重启平台，任一席位调一次 `github_branch_head` 验证能读。
4. 验证通过后收尾：env 加 `V5_GITHUB_REQUIRE_APP=1`、删掉
   `V5_GITHUB_TOKEN` 行，再到 GitHub 把旧 PAT 吊销。
   此后共用 PAT 彻底退场；新项目接入只需在 App 安装里勾上新仓库，
   并把仓库加进服务端白名单。

<!-- seat-delete fix aa5b27ef: CI trigger touch (server path) -->
<!-- seat-delete fix aa5b27ef round2: CI retrigger touch (server path) -->
<!-- seat-delete fix aa5b27ef round2: iOS Xcode retrigger touch (server path) -->
