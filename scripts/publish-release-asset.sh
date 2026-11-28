#!/usr/bin/env bash
# Publishes one or more files to the GitHub Release for the current workflow run.
#
# Each platform job calls this as soon as its installer is built, so a fast build (Windows)
# lands in the release without waiting for slower or failing platforms (Android, macOS, iOS).
# The release is created on first use; concurrent jobs racing to create it are tolerated.
#
# Usage: publish-release-asset.sh <file> [<file>...]
# Requires: gh CLI, GH_TOKEN, GITHUB_REPOSITORY, GITHUB_SHA.
set -euo pipefail

if [[ $# -eq 0 ]]; then
  echo "Usage: $0 <file> [<file>...]" >&2
  exit 1
fi

repo_root="$(cd "$(dirname "$0")/.." && pwd -P)"
repo="${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is required}"

if [[ "${GITHUB_REF_TYPE:-}" == "tag" ]]; then
  tag="${GITHUB_REF_NAME}"
elif [[ -n "${INPUT_RELEASE_TAG:-}" ]]; then
  tag="${INPUT_RELEASE_TAG}"
else
  version="$(grep -E '^VERSION_NAME=' "${repo_root}/composeApp/Configuration/DesktopVersion.properties" | head -n 1 | cut -d= -f2- | tr -d '\r' | xargs)"
  tag="v${version}-smb-${GITHUB_RUN_NUMBER:?GITHUB_RUN_NUMBER is required}"
fi

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

work_dir="$(mktemp -d)"
trap 'rm -rf "${work_dir}"' EXIT

assets=()
for file in "$@"; do
  if [[ ! -f "${file}" ]]; then
    echo "Release asset not found: ${file}" >&2
    exit 1
  fi
  name="$(basename "${file}")"
  printf '%s  %s\n' "$(sha256_of "${file}")" "${name}" > "${work_dir}/${name}.sha256"
  assets+=("${file}" "${work_dir}/${name}.sha256")
done

notes_file="${work_dir}/release-notes.md"
printf '%s\n' \
  "Installers for Nuvio with native SMB2/SMB3 indexing, automatic LAN/share detection, and client-only Built-in Tailscale remote access." \
  "" \
  "Assets are uploaded as each platform finishes building (Windows first, then Android, macOS and iOS)." \
  "" \
  "### Install" \
  "- **Windows:** Download \`Nuvio-Windows-x64-*.msi\` and run it." \
  "- **Android / Android TV:** Download the matching \`*.apk\` (\`arm64-v8a\` for most devices) and install it." \
  "- **macOS (Apple Silicon, unsigned):** Download \`Nuvio-macOS-arm64-*.dmg\`, drag Nuvio to Applications, then open via Right-click → Open (or \`xattr -cr /Applications/Nuvio.app\`)." \
  "- **iOS / iPadOS (unsigned IPA, free sideload):** Download the \`*.ipa\` (if present) and sideload with AltStore, SideStore, or Sideloadly." \
  "" \
  "### Setup SMB & Built-in Tailscale" \
  "1. Local network: **Settings → Media servers → Add Server → SMB** auto-detects LAN servers and shares." \
  "2. Outside your LAN: **Settings → Media servers → Connect with Tailscale**, sign in, then pick your Tailscale server in **Add Server → SMB**." \
  > "${notes_file}"

ensure_release() {
  if gh release view "${tag}" --repo "${repo}" >/dev/null 2>&1; then
    return 0
  fi
  # Another job may create the release at the same moment; a failed create is re-checked by the caller.
  gh release create "${tag}" \
    --repo "${repo}" \
    --target "${GITHUB_SHA:?GITHUB_SHA is required}" \
    --title "Nuvio ${tag} (SMB & Built-in Tailscale)" \
    --latest \
    --notes-file "${notes_file}" >/dev/null 2>&1 || true
}

for attempt in 1 2 3 4 5 6; do
  ensure_release
  if gh release upload "${tag}" --repo "${repo}" --clobber "${assets[@]}"; then
    echo "Published to release ${tag}:"
    printf '  %s\n' "${assets[@]}"
    exit 0
  fi
  echo "Upload attempt ${attempt} to ${tag} failed; retrying..." >&2
  sleep $((attempt * 5))
done

echo "Could not publish assets to release ${tag}." >&2
exit 1
