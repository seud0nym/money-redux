#!/usr/bin/env bash
# Checks that a version tag names the version in the root pom.xml, before anything is built or published from it.
# v0.2.0 and a candidate for it, v0.2.0-rc.1, both need the version 0.2.0. Prints pass or fail only.
set -eu
tag="${1:?usage: check-tag.sh <tag>}"
cd "$(dirname "$0")/../.."
# As in semantic versioning, no number has a leading zero: the image's tags are made by those rules.
n='(0|[1-9][0-9]*)'
if [[ ! "$tag" =~ ^v($n\.$n\.$n)(-rc\.$n)?$ ]]; then
  echo "FAIL: a version tag looks like v1.2.3 or v1.2.3-rc.1"
  exit 1
fi
version="${BASH_REMATCH[1]}"
# The project's own version: the first one in the file.
project="$(grep -m1 -oE '<version>[^<]+</version>' pom.xml | sed -E 's/<\/?version>//g')"
if [ "$version" != "$project" ]; then
  echo "FAIL: the tag is for $version, but pom.xml says $project"
  exit 1
fi
echo "PASS: the tag matches the project's version, $project"
