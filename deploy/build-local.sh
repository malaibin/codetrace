#!/bin/sh
# Optional ARM64 image assembly for networks without reliable access to Docker Hub.
set -eu
mkdir -p .cache/base
cd .cache/base
name=ubuntu-base-24.04.5-base-arm64.tar.gz
src=https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release
echo "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2  $name" > checksum
shasum -a 256 -c checksum || curl -fsSL --retry 2 "$src/$name" -o "$name"
shasum -a 256 -c checksum
docker import "$name" ct-base:24
cd ../..
builder=ct-assemble-$$
docker run --name "$builder" -v "$PWD/deploy/apt.sh:/setup:ro" -v "$PWD/.cache/linux/certifi/cacert.pem:/roots.pem:ro" ct-base:24 /bin/bash /setup
docker commit "$builder" codetrace-local:24
docker rm "$builder"
