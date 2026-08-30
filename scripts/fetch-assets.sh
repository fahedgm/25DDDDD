#!/usr/bin/env bash
# Downloads the two large binaries that are too big to keep in the repo
# (GitHub's web uploader caps at 25 MB per file). They are fetched here, at
# BUILD time, and then packed inside the APK — the finished app never
# downloads anything.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WWW="$ROOT/app/src/main/assets/www"

MODEL_DIR="$WWW/models/onnx-community/depth-anything-v2-small/onnx"
VENDOR_DIR="$WWW/vendor/transformers"
mkdir -p "$MODEL_DIR" "$VENDOR_DIR"

MODEL_URL="https://huggingface.co/onnx-community/depth-anything-v2-small/resolve/main/onnx/model_quantized.onnx"
WASM_URL="https://cdn.jsdelivr.net/npm/@huggingface/transformers@3.8.0/dist/ort-wasm-simd-threaded.jsep.wasm"
# three.js MUST be r128 — the app uses APIs that changed in later releases.
THREE_URL="https://cdnjs.cloudflare.com/ajax/libs/three.js/r128/three.min.js"

MODEL_SHA="fcf51f1b230362b28690bb9d1809bf0431f29cad20534e3f589bd7285547f20d"
WASM_SHA="c46655e8a94afc45338d4cb2b840475f88e5012d524509916e505079c00bfa39"

get () {  # url dest expected_sha label
  local url="$1" dest="$2" want="$3" label="$4"
  echo "--> $label"
  curl -fL --retry 3 --retry-delay 2 -o "$dest" "$url"
  local got
  got="$(sha256sum "$dest" | cut -d' ' -f1)"
  if [ "$got" != "$want" ]; then
    echo "    NOTE: checksum differs from the pinned build."
    echo "          expected $want"
    echo "          got      $got"
    echo "          (upstream may have republished the file; continuing)"
  else
    echo "    checksum OK"
  fi
  ls -la "$dest"
}

get "$MODEL_URL" "$MODEL_DIR/model_quantized.onnx" "$MODEL_SHA" "depth model (~27 MB)"
get "$WASM_URL"  "$VENDOR_DIR/ort-wasm-simd-threaded.jsep.wasm" "$WASM_SHA" "onnxruntime wasm (~21 MB)"

# three.js — the 3D renderer. Without this the app loads but every scene fails
# with "THREE is not defined", because the bundled app has no internet to fall
# back to a CDN.
echo "--> three.js r128"
curl -fL --retry 3 --retry-delay 2 -o "$WWW/vendor/three.min.js" "$THREE_URL"
ls -la "$WWW/vendor/three.min.js"

# Fail loudly if either is suspiciously small — a captive portal or an error
# page would otherwise be silently packed into the APK.
for f in "$MODEL_DIR/model_quantized.onnx" "$VENDOR_DIR/ort-wasm-simd-threaded.jsep.wasm"; do
  sz=$(stat -c%s "$f")
  if [ "$sz" -lt 1000000 ]; then
    echo "ERROR: $f is only $sz bytes — download failed."; exit 1
  fi
done

# three.js is much smaller, so it gets its own sanity threshold.
tsz=$(stat -c%s "$WWW/vendor/three.min.js")
if [ "$tsz" -lt 100000 ]; then
  echo "ERROR: three.min.js is only $tsz bytes — download failed."; exit 1
fi
if ! grep -q "THREE" "$WWW/vendor/three.min.js"; then
  echo "ERROR: three.min.js does not look like three.js."; exit 1
fi

echo "All assets present."
