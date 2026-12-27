#!/usr/bin/env bash
# Check the remote tag again before publishing and read its public release notes.
set -euo pipefail
tag=${RELEASE_TAG:?Missing version tag}
[[ "$tag" =~ ^(bootstrap-)?v[0-9]+\.[0-9]+\.[0-9]+(-[a-zA-Z0-9.-]+)?$ ]] || exit 1
ref="refs/tags/$tag"
git fetch --quiet --no-tags --depth=1 "$GITHUB_SERVER_URL/$GITHUB_REPOSITORY.git" "$ref:$ref"
if [[ "$(git rev-parse "$ref^{commit}")" != "$GITHUB_SHA" ]]; then
  echo "Tag does not point at the dispatched main revision." >&2
  exit 1
fi
notes=''
if [[ "$(git cat-file -t "$ref")" == tag ]]; then
  notes=$(git for-each-ref --format='%(contents:subject)' "$ref")
fi
printf '%s\n' "${notes:-me.things $tag}"
