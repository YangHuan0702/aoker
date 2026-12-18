#!/usr/bin/env bash
set -euo pipefail

repo_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
: "${REGISTRY_PREFIX:?Set REGISTRY_PREFIX to your registry host and project path}"
REGISTRY_PREFIX="${REGISTRY_PREFIX%/}"
IMAGE_TAG="${IMAGE_TAG:-$(git -C "$repo_dir" rev-parse HEAD)}"
PUSH_IMAGES="${PUSH_IMAGES:-false}"
if [[ ! "$IMAGE_TAG" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]]; then
    echo 'IMAGE_TAG must be a valid Docker image tag' >&2
    exit 2
fi
if [[ "$PUSH_IMAGES" != true && "$PUSH_IMAGES" != false ]]; then
    echo 'PUSH_IMAGES must be true or false' >&2
    exit 2
fi
modules=(platform-api gateway deploy-server)
if (( $# > 0 )); then
    modules=("$@")
fi
# Validate the complete selection before building or pushing any image.
for module in "${modules[@]}"; do
    case "$module" in
        platform-api|gateway|deploy-server) ;;
        *) echo "Unknown backend module: $module" >&2; exit 2 ;;
    esac
done

# Maven packaging runs before this script, including the Jenkins verification stage.
# Check all artifacts before building or pushing any image.
for module in "${modules[@]}"; do
    if [[ ! -f "$repo_dir/$module/target/$module-0.1.0.jar" ]]; then
        echo "Missing JAR for $module; run mvn clean package from the repository root first" >&2
        exit 2
    fi
done

for module in "${modules[@]}"; do
    image="$REGISTRY_PREFIX/aoker-$module:$IMAGE_TAG"
    echo "Building $module -> $image"
    docker build --pull --file "$repo_dir/$module/Dockerfile" --tag "$image" "$repo_dir/$module"
    if [[ "$PUSH_IMAGES" == true ]]; then
        docker push "$image"
    fi
done
