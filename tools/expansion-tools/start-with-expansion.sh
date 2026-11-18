#!/bin/sh
set -eu
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
server_home=$1
archive=$2
platform_url=${3:-https://listup.xn--rhqr8xvr4ahqsgka.com}
TSERVER_HOME=$(CDPATH= cd -- "$server_home" && pwd)
export TSERVER_HOME
TSERVER_PREPARED_CONTENT=$(python3 "$script_dir/game_expansion.py" prepare --archive "$archive" --home "$TSERVER_HOME" --platform-url "$platform_url")
export TSERVER_PREPARED_CONTENT
TSERVER_GAME_DIR=${TSERVER_GAME_DIR:-$TSERVER_HOME/engine/official115}
export TSERVER_GAME_DIR
cd -- "$TSERVER_HOME"
exec "$TSERVER_HOME/bin/tserver"
