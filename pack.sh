#!/usr/bin/env bash
# Puts the built server and what its installer needs into dist/facet-mcp-<version>.tar.gz, with its
# SHA-256 beside it. Build first (./mvnw package). The release workflow runs this.
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
NAME="facet-mcp-${1:?which version?}"
rm -rf dist && mkdir -p "dist/$NAME/config" "dist/$NAME/voiceprint"
cp target/facet-mcp.jar install.sh README.md RELEASE.md LICENSE THIRD-PARTY.md "dist/$NAME/"
cp config/application.example.yml "dist/$NAME/config/"
cp voiceprint/voiceprint_server.py voiceprint/requirements.txt "dist/$NAME/voiceprint/"
tar -czf "dist/$NAME.tar.gz" -C dist "$NAME"
rm -rf "dist/${NAME:?}"
(cd dist && sha256sum "$NAME.tar.gz" > "$NAME.tar.gz.sha256")
ls -l dist
