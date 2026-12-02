# 萝卜影音 · 多插件统一热更新仓库 (`luobo-hotfix`)

本仓库采用 **Monorepo 多插件目录架构**，统一托管萝卜影音各业务域的可验证热更新配置与动态 DEX 引擎：

- GitHub 主构建与发布仓：`https://github.com/loyihao/luobo-hotfix`
- 腾讯云 CNB 国内高速镜像：`https://cnb.cool/luobo-apps/luobo-hotfix`

## 目录结构

```text
luobo-hotfix/
├── .github/workflows/
│   ├── publish-hongguo.yml        # path: plugins/hongguo/** 触发 → hongguo-vN
│   └── publish-fanqie.yml         # path: plugins/fanqie/**  触发 → fanqie-vN
├── shared/libs/
│   └── bridge-api.jar             # :hotfix-bridge (API v3) 编译契约包
├── plugins/
│   ├── hongguo/                   # 红果短剧播控插件 (pluginId = hongguo)
│   └── fanqie/                    # 番茄小说协议插件 (pluginId = fanqie)
├── dist/
│   ├── hongguo/{manifest.json, hongguo-patch.dex}
│   └── fanqie/{manifest.json, fanqie-patch.dex}
└── tools/
    ├── build_hotfix.py            # 多插件通用打包与签名脚本 (--plugin-id)
    └── EcdsaSigner.java           # ECDSA P-256 签名与 SHA-256 工具
```

## 日常热更新操作

- **仅改红果/番茄接口域名、版本、路线开关或配置**：编辑对应插件目录下的 `hotfix-config.json`（务必将 `patchVersion` 递增 +1）并提交到 `main`。对应 Workflow 将自动编译签名并同步至 CNB + jsDelivr。
- **主工程升级 `:hotfix-bridge` ABI**：运行 `.\gradlew.bat :hotfix-bridge:bundleLibCompileToJarDebug`，将 `classes.jar` 覆盖至 `shared/libs/bridge-api.jar` 并推送。
