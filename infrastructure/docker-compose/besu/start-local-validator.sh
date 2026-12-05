#!/usr/bin/env bash
set -euo pipefail

store=$1
shift
network="$store/network"
mkdir -p "$store/chain"

if [[ ! -d "$network" ]]; then
    umask 077
    scratch=$(mktemp -d "$store/.qbft.XXXXXXXX")
    trap 'rm -rf -- "$scratch"' EXIT
    besu operator generate-blockchain-config \
        --config-file=/etc/lifeos/besu/network-config.json --to="$scratch/network"
    chown -R besu:besu "$scratch/network"
    mv -T -- "$scratch/network" "$network"
    rm -rf -- "$scratch"
    trap - EXIT
fi

keys=("$network"/keys/*/key.priv)
if [[ ${#keys[@]} != 1 || ! -f "${keys[0]}" ]]; then
    echo "The local Besu volume must contain a single generated validator key" >&2
    exit 1
fi
exec besu-entry.sh --genesis-file="$network/genesis.json" --node-private-key-file="${keys[0]}" \
    --data-path="$store/chain" "$@"
