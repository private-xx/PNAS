#!/usr/bin/env bash
set -euo pipefail

# 用法: scripts/gen-self-signed-cert.sh [输出目录 [额外域名或 IP ...]]
repo_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
out_dir=${1:-"$repo_root/deploy/certs"}
if (( $# > 0 )); then
    shift
fi

san='DNS:localhost,IP:127.0.0.1'
for host in "$@"; do
    if [[ $host =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ || $host =~ ^[0-9a-fA-F:.]*:[0-9a-fA-F:.]*$ ]]; then
        entry="IP:$host"
    elif [[ $host =~ ^[a-zA-Z0-9]([a-zA-Z0-9.-]*[a-zA-Z0-9])?\.?$ ]]; then
        entry="DNS:$host"
    else
        printf '无效的域名或 IP：%s\n' "$host" >&2
        exit 1
    fi
    case ",$san," in
        *",$entry,"*) ;;
        *) san+=",$entry" ;;
    esac
done

umask 077
mkdir -p -- "$out_dir"
if [[ -e $out_dir/server.crt || -L $out_dir/server.crt || -e $out_dir/server.key || -L $out_dir/server.key ]]; then
    printf '输出目录已有 server.crt 或 server.key：%s\n' "$out_dir" >&2
    exit 1
fi

tmp_dir=$(mktemp -d "$out_dir/.pnas-tls.XXXXXX")
trap 'rm -rf -- "$tmp_dir"' EXIT
openssl req -x509 -newkey rsa:2048 -nodes -days 365 -subj '/CN=localhost' \
    -addext "subjectAltName=$san" \
    -addext 'basicConstraints=critical,CA:FALSE' \
    -addext 'keyUsage=critical,digitalSignature,keyEncipherment' \
    -addext 'extendedKeyUsage=serverAuth' \
    -keyout "$tmp_dir/server.key" -out "$tmp_dir/server.crt"

chmod 600 "$tmp_dir/server.key"
chmod 644 "$tmp_dir/server.crt"
ln -- "$tmp_dir/server.key" "$out_dir/"
if ! ln -- "$tmp_dir/server.crt" "$out_dir/"; then
    rm -- "$out_dir/server.key"
    exit 1
fi
