# 萝卜影音 · 红果热更新仓库指南

本仓库同时对接：
- GitHub 主构建与发布仓：`https://github.com/loyihao/luobo-hongguo-hotfix`
- 腾讯云 CNB 国内高速镜像：`https://cnb.cool/luobo-apps/luobo-hongguo-hotfix`

## 一、首次启用只需 2 个 GitHub Secret

打开 GitHub 仓库 → **Settings → Secrets and variables → Actions → New repository secret**：

1. **`HOTFIX_SIGN_PRIVATE_KEY`（必填）**
   - 填入本次配套生成的 PKCS#8 ECDSA P-256 Base64 私钥。
   - **严禁把私钥提交到仓库代码里**。
2. **`CNB_GIT_TOKEN`（推荐，用于全自动同步到国内 CNB）**
   - 在 `cnb.cool` 右上角头像 → 个人设置 → 访问令牌 → 创建包含仓库读写权限的 Token，粘进来。
   - 填好后每次向 GitHub 推送修改，Actions 会自动把签名产物推回 GitHub 并同步至 CNB。

## 二、日常热更新怎么用（零服务器免发包）

### 场景 A：只改接口地址 / `aid` / `versionCode` / 开关 / 紧急回滚 BuiltIn
1. 直接在 GitHub 网页打开 `hotfix-config.json` 点编辑：
   - 把 `patchVersion` **递增**（例如 `1 -> 2`）；
   - 修改 `config` 里的字段（或者把 `forceBuiltIn` 改为 `true` 一键退回主包内置逻辑）；
   - 点击 **Commit changes** 提交。
2. 等约 20~40 秒 Actions 绿勾跑完，App 客户端即可自动拉取并生效。

### 场景 B：红果改了签名算法或需要接入开源新代码
1. 把修复后的 Kotlin 取流/签名逻辑放进 `src/main/java/com/luobo/hongguo/patch/HotfixHongguoEngine.kt`。
2. 在 `hotfix-config.json` 里设置：
   - `"dexEnabled": true`
   - `"patchVersion"` 递增 +1
3. Push 到 `main`（或提交网页编辑），Actions 会自动编译 `dist/hongguo-patch.dex`、签名 `dist/manifest.json`、打 `@v<patchVersion>` Tag 并同步至 CNB 镜像。

## 三、主工程更新了 `:hongguo-bridge` 接口怎么办？
若主工程 `LuoboAudioVideo` 升级了 `:hongguo-bridge` 模块的接口：
1. 运行 `.\gradlew.bat :hongguo-bridge:bundleLibCompileToJarDebug`
2. 把 `hongguo-bridge/build/intermediates/compile_library_classes_jar/debug/bundleLibCompileToJarDebug/classes.jar` 覆盖本仓库 `libs/bridge-api.jar` 提交即可。
