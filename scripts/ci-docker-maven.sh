#!/usr/bin/env bash
set -euo pipefail

dockerfile="$1"
context="$2"
shift 2

repository="$HOME/.m2/repository"
mkdir -p "$repository"
build=(docker buildx build --file "$dockerfile" --build-context "maven-repository=$repository")
"${build[@]}" --load "$@" "$context"

# Keep the input context stable until both targets have used the same build stage.
export_dir="$(mktemp -d)"
trap 'rm -rf -- "$export_dir"' EXIT
"${build[@]}" --target maven-repository-export --output "type=local,dest=$export_dir" "$context"
cp -a --no-preserve=ownership "$export_dir/." "$repository/"
