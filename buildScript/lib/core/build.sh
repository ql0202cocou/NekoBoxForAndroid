#!/usr/bin/env bash

source "buildScript/init/env.sh"
export CGO_ENABLED=1

cd libcore

./build.sh || exit 1
