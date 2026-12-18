#!/usr/bin/env bash
# Exercise LAN CPU startup without talking to an actual Docker daemon or GPU VM.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
mkdir "$tmp/bin" "$tmp/scripts"
cp "$root/scripts/start-lan-cpu.sh" "$tmp/scripts/"
echo 'POSTGRES_PASSWORD=keep-original-value' >"$tmp/.env"
cp "$tmp/.env" "$tmp/env.expected"
cat >"$tmp/bin/docker" <<'MOCK'
#!/usr/bin/env bash
echo "docker $*" >>"$CALLS"
case "$*" in
    *'network inspect -f {{.Driver}} {{.Internal}}'*) echo 'bridge true' ;;
    *'network inspect -f {{(index .IPAM.Config 0).Gateway}}'*) echo 172.18.0.1 ;;
    *'config --services') printf '%s\n' postgres object-store analytics frida stt-service finalization-worker ;;
    *'up -d'*) [[ "$JUDGE_THREADS" = 12 && "$FINAL_TRANSCRIPTION_MODE" = full ]] ;;
    *'curl'*'9002/ready') cat >/dev/null ;;
esac
MOCK
cat >"$tmp/bin/sudo" <<'MOCK'
#!/usr/bin/env bash
case "$*" in
    *'-Hltnp'*'9000'*|*'-Hltnp'*'9002'*)
        if [[ "$SCENARIO" = reuse ]]; then
            echo 'LISTEN 0 128 172.18.0.1:9000 0.0.0.0:* users:(("ssh",pid=123,fd=4))'
        fi ;;
    *'-Hltnp'*'9004'*)
        if [[ "$SCENARIO" = conflict ]]; then
            echo 'LISTEN 0 128 172.18.0.1:9004 0.0.0.0:* users:(("other",pid=456,fd=5))'
        fi ;;
    *'-Htnp state established'*'10.0.30.50'*)
        echo '0 0 10.0.30.100:33222 10.0.30.50:22 users:(("ssh",pid=123,fd=3))' ;;
    *) exit 2 ;;
esac
MOCK
cat >"$tmp/bin/curl" <<'MOCK'
#!/usr/bin/env bash
echo "curl $*" >>"$CALLS"
if [[ "$*" == *9002/ready ]]; then cat >/dev/null; fi
if [[ "$*" == *9004/health && "$SCENARIO" = unready ]]; then exit 22; fi
MOCK
cat >"$tmp/bin/ssh" <<'MOCK'
#!/usr/bin/env bash
echo "ssh $*" >>"$CALLS"
MOCK
cat >"$tmp/bin/uname" <<'MOCK'
#!/usr/bin/env bash
echo Linux
MOCK
chmod +x "$tmp/bin/"*
export PATH="$tmp/bin:$PATH" CALLS="$tmp/calls"
token=0123456789abcdefghijklmnopqrstuvwxyz
run() {
    : >"$CALLS"
    printf '%s\n' "$token" |
        SCENARIO="$1" bash "$tmp/scripts/start-lan-cpu.sh" efimok05@10.0.30.50 >/dev/null
}
run clean
for port in 9000 9002 9004; do
    grep -Eq "^ssh.*-L 172\.18\.0\.1:$port:127\.0\.0\.1:$port" "$CALLS"
done
grep -Eq '^docker.*up -d.*postgres object-store analytics frida stt-service finalization-worker$' "$CALLS"
grep -Eq '^docker.*exec -T stt-service curl.*9004/health' "$CALLS"
run reuse
grep -Eq '^ssh.*-L 172\.18\.0\.1:9004:127\.0\.0\.1:9004' "$CALLS"
if grep -Eq '^ssh.*-L 172\.18\.0\.1:(9000|9002)' "$CALLS"; then exit 1; fi
if run conflict || grep -Eq '^ssh| up -d ' "$CALLS"; then exit 1; fi
if run unready || grep -Fq ' up -d ' "$CALLS"; then exit 1; fi
if grep -Fq "$token" "$CALLS"; then exit 1; fi
cmp "$tmp/.env" "$tmp/env.expected"
printf 'LAN launcher: three new forwards, legacy reuse, port conflict, Whisper readiness and original credentials verified.\n'
