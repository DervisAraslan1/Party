#!/usr/bin/env bash
# Party rölesini VoidPanel sunucusuna kurar ya da günceller (aynı komut).
#   Kullanım: ./deploy/sunucu-kur.sh [alan-adı]      (varsayılan: party.voidsoft.com.tr)
#   SSH hedefi SSH_HOST ile değişir (varsayılan: voidsoft).
# Yapı: tek konteyner "party" (voidpanel.managed=1), kalıcı veri yok, port sadece 127.0.0.1'de;
# dışarıya Caddy açar (HTTPS + WebSocket, wss://<alan-adı>/ws).
set -euo pipefail
cd "$(dirname "$0")/.."

HOST="${1:-party.voidsoft.com.tr}"
SSH_HOST="${SSH_HOST:-voidsoft}"
if [[ ! "$HOST" =~ ^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$ ]]; then echo "geçersiz alan adı: $HOST" >&2; exit 1; fi

# İndirme sayfasındaki (ana) APK: deploy/ana-surum'daki sürüm (dosya yoksa build.gradle'daki).
# build.gradle'daki sürüm ana sürümden farklıysa o da TEST olarak /test/Party.apk'ya konur.
# Test sürümünü ana yapmak: deploy/ana-surum'u güncelle, betiği tekrar çalıştır.
code_ver=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
ver=$(tr -d ' \r\n' < deploy/ana-surum 2>/dev/null || true); ver=${ver:-$code_ver}
apk="dist/Party-$ver.apk"
[ -f "$apk" ] || { echo "APK yok: $apk (önce ./gradlew assembleRelease ve dist/'e kopyala)" >&2; exit 1; }
test_ver=""
if [ "$code_ver" != "$ver" ]; then
  test_ver=$code_ver
  [ -f "dist/Party-$test_ver.apk" ] || { echo "test APK yok: dist/Party-$test_ver.apk" >&2; exit 1; }
fi

echo "==> paketleniyor (APK $ver${test_ver:+, test $test_ver})"
stage=$(mktemp -d)
cp deploy/Dockerfile server/main.js server/package.json server/package-lock.json "$stage/"
cp -r server/public "$stage/public"
cp "$apk" "$stage/public/Party.apk"
if [ -n "$test_ver" ]; then cp "dist/Party-$test_ver.apk" "$stage/public/Party-test.apk"; fi
size=$(wc -c < "$apk")
printf '{"version":"%s","sizeMb":"%s","test":"%s"}\n' "$ver" "$(awk "BEGIN{printf \"%.1f\", $size/1048576}")" "$test_ver" > "$stage/public/version.json"
tar -czf "$stage.tgz" -C "$stage" .
scp -q "$stage.tgz" "$SSH_HOST:/tmp/party-build.tgz"
rm -rf "$stage" "$stage.tgz"

echo "==> sunucuda kuruluyor"
ssh "$SSH_HOST" HOST="$HOST" 'bash -s' <<'REMOTE'
set -euo pipefail
b=/tmp/party-build
rm -rf "$b"; mkdir -p "$b"
tar -xzf /tmp/party-build.tgz -C "$b"; rm -f /tmp/party-build.tgz
docker build -q -t party-relay:latest "$b" >/dev/null
rm -rf "$b"
echo "imaj hazır: party-relay:latest"

port=""
if docker inspect party >/dev/null 2>&1; then
  port=$(docker port party 8790 | head -1 | sed 's/.*://')
  docker stop -t 5 party >/dev/null || true
  docker rm -f party >/dev/null
fi
if [ -z "$port" ]; then
  # durmuş konteynerlerin portları "docker ps"te görünmez; hepsinin ayarına bakılır
  used=$(docker ps -aq | xargs -r docker inspect -f '{{range $k, $v := .HostConfig.PortBindings}}{{range $v}}{{.HostPort}} {{end}}{{end}}')
  for p in $(seq 20000 29999); do
    if ! ss -ltn | grep -q ":$p " && ! grep -qw "$p" <<<"$used"; then port=$p; break; fi
  done
fi
docker run -d --name party --label voidpanel.managed=1 --restart unless-stopped \
  --log-driver json-file --log-opt max-size=10m --log-opt max-file=3 \
  --memory 128m -p "127.0.0.1:$port:8790" party-relay:latest >/dev/null
code=000
for i in $(seq 1 20); do
  code=$(curl -s -o /dev/null -w '%{http_code}' "127.0.0.1:$port/health" || true)
  [ "$code" = 200 ] && break
  sleep 1
done
echo "röle: 127.0.0.1:$port -> $code"
[ "$code" = 200 ] || { docker logs --tail 40 party >&2; exit 1; }

python3 - "$HOST" "$port" <<'PY'
import json, sys, datetime, os
host, port = sys.argv[1], sys.argv[2]
p = "/var/lib/voidpanel/domains.json"
lst = json.load(open(p)) if os.path.exists(p) else []
up = "127.0.0.1:" + port
for d in lst:
    if d["host"] == host:
        if d.get("upstream") == up and d.get("app") == "party":
            sys.exit(0)
        d.update({"kind": "app", "app": "party", "upstream": up})
        break
else:
    lst.append({"host": host, "kind": "app", "app": "party", "upstream": up,
                "created": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")})
tmp = p + ".tmp"
json.dump(lst, open(tmp, "w"), indent=2); os.chmod(tmp, 0o600); os.replace(tmp, p)
print("alan adı kaydedildi:", host)
open("/tmp/vp-restart-party", "w").write("1")
PY
if [ -f /tmp/vp-restart-party ]; then
  rm -f /tmp/vp-restart-party
  systemctl restart voidpanel; sleep 3
  echo "panel yeniden başlatıldı (Caddy ayarı + SSL)"
fi
docker image prune -f >/dev/null
REMOTE
echo "==> bitti: wss://$HOST/ws"
