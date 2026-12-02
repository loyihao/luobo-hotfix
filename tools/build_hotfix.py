#!/usr/bin/env python3
"""
Builds signed dist/manifest.json (and references dist/hongguo-patch.dex when enabled).
Private key is read strictly from env HOTFIX_SIGN_PRIVATE_KEY and never stored in files.
"""

import argparse
import base64
import datetime
import json
import os
import subprocess
import sys
import tempfile


DEFAULT_GITHUB_REPO = "loyihao/luobo-hongguo-hotfix"
DEFAULT_CNB_REPO = "luobo-apps/luobo-hongguo-hotfix"


def run_signer(args_list):
    script_dir = os.path.dirname(os.path.abspath(__file__))
    signer_java = os.path.join(script_dir, "EcdsaSigner.java")
    out = subprocess.check_output(["java", signer_java] + args_list, text=True)
    return out.strip()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--config", default="hotfix-config.json")
    parser.add_argument("--dex", default="dist/hongguo-patch.dex")
    parser.add_argument("--out-manifest", default="dist/manifest.json")
    parser.add_argument("--github-repo", default=DEFAULT_GITHUB_REPO)
    parser.add_argument("--cnb-repo", default=DEFAULT_CNB_REPO)
    args = parser.parse_args()

    with open(args.config, "r", encoding="utf-8") as f:
        cfg_root = json.load(f)

    patch_version = int(cfg_root["patchVersion"])
    min_host_api_version = int(cfg_root.get("minHostApiVersion", 2))
    max_host_api_version = int(cfg_root.get("maxHostApiVersion", 0))
    force_built_in = bool(cfg_root.get("forceBuiltIn", False))
    dex_enabled = bool(cfg_root.get("dexEnabled", False))
    dex_entry_class = cfg_root.get("dexEntryClass", "com.luobo.hongguo.patch.HotfixHongguoEngine")
    notes = str(cfg_root.get("notes", ""))
    patch_tag = f"v{patch_version}"

    dex_obj = {"enabled": False}
    if dex_enabled and not force_built_in:
        if not os.path.isfile(args.dex):
            print(f"ERROR: dexEnabled=true but dex file missing: {args.dex}", file=sys.stderr)
            sys.exit(1)
        dex_sha = run_signer(["sha256", args.dex])
        dex_size = os.path.getsize(args.dex)
        dex_obj = {
            "enabled": True,
            "entryClass": dex_entry_class,
            "sha256": dex_sha,
            "sizeBytes": dex_size,
            "mirrors": [
                f"https://cnb.cool/{args.cnb_repo}/-/git/raw/{patch_tag}/dist/hongguo-patch.dex",
                f"https://fastly.jsdelivr.net/gh/{args.github_repo}@{patch_tag}/dist/hongguo-patch.dex",
                f"https://testingcf.jsdelivr.net/gh/{args.github_repo}@{patch_tag}/dist/hongguo-patch.dex",
                f"https://cdn.jsdelivr.net/gh/{args.github_repo}@{patch_tag}/dist/hongguo-patch.dex",
                f"https://raw.githubusercontent.com/{args.github_repo}/{patch_tag}/dist/hongguo-patch.dex",
            ],
        }

    payload = {
        "schemaVersion": 1,
        "patchVersion": patch_version,
        "minHostApiVersion": min_host_api_version,
        "maxHostApiVersion": max_host_api_version,
        "forceBuiltIn": force_built_in,
        "patchTag": patch_tag,
        "publishedAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "notes": notes,
        "config": cfg_root.get("config", {}),
        "dex": dex_obj,
    }
    payload_bytes = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    payload_b64 = base64.b64encode(payload_bytes).decode("ascii")

    with tempfile.NamedTemporaryFile(delete=False) as tmp:
        tmp.write(payload_bytes)
        tmp_path = tmp.name

    try:
        signature_b64 = run_signer(["sign", tmp_path])
    finally:
        if os.path.exists(tmp_path):
            os.remove(tmp_path)

    envelope = {
        "schemaVersion": 1,
        "patchVersion": patch_version,
        "payloadBase64": payload_b64,
        "signature": signature_b64,
        "_readablePreview": payload,
    }

    os.makedirs(os.path.dirname(os.path.abspath(args.out_manifest)), exist_ok=True)
    with open(args.out_manifest, "w", encoding="utf-8") as f:
        json.dump(envelope, f, ensure_ascii=False, indent=2)
        f.write("\n")

    print(f"Signed manifest generated: {args.out_manifest} (patchVersion={patch_version}, dexEnabled={dex_obj['enabled']})")


if __name__ == "__main__":
    main()
