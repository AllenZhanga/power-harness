#!/usr/bin/env bash
# Reproducible Linux x86_64 toolchain and local secrets. Existing secrets are preserved.
set -euo pipefail
cd "$(dirname "$0")/.."
if [ "$(uname -m)" != x86_64 ] || [ "$(uname -s)" != Linux ]; then
  echo 'Install JDK 21, Maven 3.9 and Node 22 for your platform; scripts/setup.sh targets Linux x86_64.' >&2
  exit 1
fi
IRIS_TOOLCHAINS="$HOME/.cache/iris/toolchains"
mkdir -p "$IRIS_TOOLCHAINS" .run
fetch() {
  local url="$1" archive="$2" digest="$3" target="$4"
  if [ -d "$IRIS_TOOLCHAINS/$target" ]; then return; fi
  if [ ! -f "$IRIS_TOOLCHAINS/$archive" ]; then curl --fail --location --retry 2 "$url" -o "$IRIS_TOOLCHAINS/$archive"; fi
  echo "$digest  $IRIS_TOOLCHAINS/$archive" | sha256sum --check --status
  tar -xf "$IRIS_TOOLCHAINS/$archive" -C "$IRIS_TOOLCHAINS"
}
fetch 'https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_x64_linux_hotspot_21.0.13.1_2.tar.gz' jdk21.tar.gz bb8a93f9ae6e7a693b2b721e85dbeff26ae1a77447985a8d7afcdd9c7cf6222e 'jdk-21.0.13.1+2'
fetch 'https://archive.apache.org/dist/maven/maven-3/3.9.11/binaries/apache-maven-3.9.11-bin.tar.gz' maven.tar.gz 4b7195b6a4f5c81af4c0212677a32ee8143643401bc6e1e8412e6b06ea82beac apache-maven-3.9.11
fetch 'https://nodejs.org/dist/v22.16.0/node-v22.16.0-linux-x64.tar.xz' node.tar.xz f4cb75bb036f0d0eddf6b79d9596df1aaab9ddccd6a20bf489be5abe9467e84e node-v22.16.0-linux-x64
python3 - <<'PY'
from pathlib import Path
import os,re,secrets
folder=Path('.secrets');folder.mkdir(mode=0o700,exist_ok=True);folder.chmod(0o700)
values={'admin-password':secrets.token_urlsafe(24),'iris-api-key':'iris_dev_'+secrets.token_urlsafe(32),'encryption-key':secrets.token_urlsafe(48)}
source=os.environ.get('IRIS_DEEPSEEK_KEY_FILE')
if source and not (folder/'deepseek-api-key').exists():
    keys=re.findall(r'sk-[A-Za-z0-9_-]{16,}',Path(source).read_text())
    if keys:values['deepseek-api-key']=keys[0]
for name,value in values.items():
    path=folder/name
    if not path.exists():
        fd=os.open(path,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
        with os.fdopen(fd,'w') as file:file.write(value+'\n')
    path.chmod(0o600)
print('Local secrets are ready in .secrets (existing values preserved).')
PY
source scripts/env.sh
npm ci --prefix iris-console
./scripts/docker.sh info >/dev/null
printf '%s\n' 'Setup complete. Next: ./scripts/build.sh && ./scripts/start.sh'
