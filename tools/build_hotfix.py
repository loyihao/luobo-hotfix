#!/usr/bin/env python3
"""
Multi-plugin manifest builder & ECDSA P-256 signer for the luobo-hotfix monorepo.
Reads PKCS#8 Base64 private key strictly from env HOTFIX_SIGN_PRIVATE_KEY.
"""

import argparse
import base64
import datetime
import json
import os
import subprocess
import sys
import tempfile


DEFAULT_GITHUB_REPO = "loyihao/luobo-hotfix"
DEFAULT_CNB_REPO = "luobo-apps/luobo-hotfix"


def run_signer(args_list):
    script_dir = os.path.dirname(os.path.abspath(__file__))
    signer_java = os.path.join(script_dir, "EcdsaSigner.java")
    out = subprocess.check_output(["java", signer_java] + args_list, text=True)
    return out.strip()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--plugin-id", required=True, help="Target plugin id, e.g. hongguo or fanqie")
    parser.add_argument("--config", required=True, help="Path to plugin hotfix-config.json")
    parser.add_argument("--dex", required=True, help="Path to compiled DEX artifact")
    parser.add_argument("--out-manifest", required=True, help="Output manifest.json path")
    parser.add_argument("--github-repo", default=DEFAULT_GITHUB_REPO)
    parser.add_argument("--cnb-repo", default=DEFAULT_CNB_REPO)
    args = parser.parse_args()

    plugin_id = args.plugin_id.strip().lower()
    with open(args.config, "r", encoding="utf-8") as f:
        cfg_root = json.load(f)

    cfg_plugin_id = str(cfg_root.get("pluginId", plugin_id)).strip().lower()
    if cfg_plugin_id != plugin_id:
        print(f"ERROR: config pluginId={cfg_plugin_id} != --plugin-id={plugin_id}", file=sys.stderr)
        sys.exit(1)

    patch_version = int(cfg_root["patchVersion"])
    min_host_api_version = int(cfg_root.get("minHostApiVersion", 3))
    max_host_api_version = int(cfg_root.get("maxHostApiVersion", 0))
    force_built_in = bool(cfg_root.get("forceBuiltIn", False))
    dex_enabled = bool(cfg_root.get("dexEnabled", False))
    dex_entry_class = str(cfg_root["dexEntryClass"]).strip()
    notes = str(cfg_root.get("notes", ""))
    patch_tag = f"{plugin_id}-v{patch_version}"

    dex_filename = os.path.basename(args.dex)
    dex_rel_path = f"dist/{plugin_id}/{dex_filename}"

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
                f"https://cnb.cool/{args.cnb_repo}/-/git/raw/{patch_tag}/{dex_rel_path}",
                f"https://testingcf.jsdelivr.net/gh/{args.github_repo}@{patch_tag}/{dex_rel_path}",
                f"https://fastly.jsdelivr.net/gh/{args.github_repo}@{patch_tag}/{dex_rel_path}",
                f"https://cdn.jsdelivr.net/gh/{args.github_repo}@{patch_tag}/{dex_rel_path}",
                f"https://raw.githubusercontent.com/{args.github_repo}/{patch_tag}/{dex_rel_path}",
            ],
        }

    payload = {
        "pluginId": plugin_id,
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
        "pluginId": plugin_id,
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

    print(
        f"Signed manifest generated: {args.out_manifest} "
        f"(pluginId={plugin_id}, patchVersion={patch_version}, tag={patch_tag}, dexEnabled={dex_obj['enabled']})"
    )


if __name__ == "__main__":
    main()
