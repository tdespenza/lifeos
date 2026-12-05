#!/usr/bin/env bash
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
scratch="$(mktemp -d)"
namespace="lifeos-root-$(basename "$scratch" | tr '[:upper:]' '[:lower:]' | tr -cd 'a-z0-9')"
containers=()
cleanup() {
    local status=$?
    if (( status != 0 )); then
        for container in "${containers[@]}"; do
            docker logs --tail 20 "$container" >&2 || true
        done
    fi
    for ((i=${#containers[@]}-1; i>=0; i--)); do
        docker rm -fv "${containers[i]}" >/dev/null || true
    done
    rm -rf -- "$scratch"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

cd "$repo"
mkdir -p "$scratch/home" "$scratch/gradle" "$scratch/probe"
# Optional isolated Gradle cache populated by the caller. Application containers have fresh filesystems.
gradle_cache="${ROOT_ANCHOR_TEST_GRADLE_HOME:-$scratch/gradle}"
HOME="$scratch/home" GRADLE_USER_HOME="$gradle_cache" ./gradlew --no-daemon --max-workers=3 \
    :services:trust-ledger-service:bootJar :services:gateway-service:bootJar
HOME="$scratch/home" npm --prefix "$scratch/probe" --cache "$scratch/npm" install \
    --ignore-scripts --no-audit --no-fund --save-exact ethers@6.15.0 solc@0.8.28
cp scripts/test-fixtures/root-anchor-besu.cjs "$scratch/probe/"
cp contracts/trust-ledger/src/main/solidity/AnchorRegistry.sol "$scratch/probe/"

fixture_secret() {
    node -p 'require("node:crypto").randomBytes(32).toString("hex")'
}
postgres_password="$(fixture_secret)"
trust_token="$(fixture_secret)"
media_token="$(fixture_secret)"
gateway_token="$(fixture_secret)"
gateway_rate_key="$(fixture_secret)"

start() {
    local label=$1
    shift
    local id
    id=$(docker run -d --name "$namespace-$label" "$@")
    containers+=("$id")
}

# No published ports and no route to the host or any other network. TCP protocol tests use
# loopback inside this disposable namespace. Docker exec is the only entry point for the probe.
start probe --network none -v "$scratch/probe:/fixture:ro" -v "$scratch:/data" node:22-bookworm sleep 600
net=(--network "container:$namespace-probe")
start postgres "${net[@]}" -e POSTGRES_PASSWORD="$postgres_password" -e POSTGRES_DB=trust postgres:17-alpine \
    -c listen_addresses=127.0.0.1
start redis "${net[@]}" redis:7.4-alpine redis-server --bind 127.0.0.1 --save "" --appendonly no
start kafka "${net[@]}" -e KAFKA_NODE_ID=1 -e KAFKA_PROCESS_ROLES=broker,controller \
    -e KAFKA_LISTENERS=PLAINTEXT://127.0.0.1:9092,CONTROLLER://127.0.0.1:9093 \
    -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://127.0.0.1:9092 \
    -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@127.0.0.1:9093 \
    -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT \
    -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 -e KAFKA_AUTO_CREATE_TOPICS_ENABLE=false apache/kafka:4.3.1
start besu "${net[@]}" -v "$repo/infrastructure/docker-compose/besu:/etc/lifeos/besu:ro" \
    --entrypoint /bin/bash hyperledger/besu:26.7.1 /etc/lifeos/besu/start-local-validator.sh /tmp/lifeos-besu \
    --p2p-interface=127.0.0.1 --discovery-enabled=false --nat-method=NONE --min-gas-price=0 --rpc-http-enabled \
    --rpc-http-host=127.0.0.1 --rpc-http-api=ETH,NET,WEB3,TXPOOL

probe=(docker exec "$namespace-probe" node /fixture/root-anchor-besu.cjs)
"${probe[@]}" deploy
docker exec -d "$namespace-probe" node /fixture/root-anchor-besu.cjs fixtures
docker exec "$namespace-kafka" sh -c 'printf "127.0.0.1 localhost %s\n" "$(cat /etc/hostname)" > /tmp/root-anchor-hosts'
kafka_options=JAVA_TOOL_OPTIONS=-Djdk.net.hosts.file=/tmp/root-anchor-hosts
kafka=(docker exec -e "$kafka_options" "$namespace-kafka")
topic=lifeos.trust.merkle-root-anchor.requested.v1
for suffix in '' '.DLT'; do
    "${kafka[@]}" /opt/kafka/bin/kafka-topics.sh --bootstrap-server 127.0.0.1:9092 \
        --create --topic "$topic$suffix" --partitions 1 --replication-factor 1
done

address="$(node -p 'require(process.argv[1]).address' "$scratch/contract.json")"
signer="$(printf '%064d' 3)"
boot_jar() {
    local service=$1 newest= jar
    for jar in "$repo/services/$service/build/libs/$service"-*.jar; do
        if [[ -f "$jar" && "$jar" != *-plain.jar && ( -z "$newest" || "$jar" -nt "$newest" ) ]]; then
            newest=$jar
        fi
    done
    if [[ -z "$newest" ]]; then
        echo "Missing bootJar for $service" >&2
        return 1
    fi
    printf '%s\n' "$newest"
}
trust_jar="$(boot_jar trust-ledger-service)"
gateway_jar="$(boot_jar gateway-service)"
start trust "${net[@]}" -v "$trust_jar:/app.jar:ro" \
    -e TRUST_LEDGER_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:5432/trust \
    -e TRUST_LEDGER_DATASOURCE_USERNAME=postgres -e TRUST_LEDGER_DATASOURCE_PASSWORD="$postgres_password" \
    -e IDENTITY_TRUST_LEDGER_WORKLOAD_TOKEN="$trust_token" \
    -e IDENTITY_MEDIA_WORKLOAD_TOKEN="$media_token" -e TRUST_LEDGER_ROOT_ANCHOR_ENABLED=true \
    -e TRUST_LEDGER_ROOT_ANCHOR_SIGNER_PRIVATE_KEY="$signer" -e TRUST_LEDGER_ROOT_ANCHOR_CONFIRMATION_DEPTH=3 \
    -e TRUST_LEDGER_BESU_RPC_URL=http://127.0.0.1:8546 -e TRUST_LEDGER_BESU_CONTRACT_ADDRESS="$address" \
    -e TRUST_LEDGER_BESU_REQUEST_TIMEOUT=1s eclipse-temurin:25-jre java --enable-preview -jar /app.jar
start gateway "${net[@]}" -v "$gateway_jar:/app.jar:ro" -e IDENTITY_GATEWAY_WORKLOAD_TOKEN="$gateway_token" \
    -e LIFEOS_GATEWAY_RATE_LIMIT_KEY_SECRET="$gateway_rate_key" \
    eclipse-temurin:25-jre java --enable-preview -jar /app.jar
"${probe[@]}" verify

sql=(docker exec "$namespace-postgres" psql -X -At -v ON_ERROR_STOP=1 -U postgres -d trust)
request_id="$(node -p 'require(process.argv[1]).id' "$scratch/confirmed.json")"
event_id="$("${sql[@]}" -c "SELECT root_event_id FROM trust_digest_anchor_request WHERE request_id = '$request_id'")"
[[ -n "$event_id" ]]
"${kafka[@]}" /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server 127.0.0.1:9092 --topic "$topic" \
    --from-beginning --max-messages 2 --timeout-ms 10000 --property print.key=true > "$scratch/events"
node - "$scratch" "$event_id" <<'JS'
const assert = require("node:assert/strict");
const fs = require("node:fs");
const [, , dir, eventId] = process.argv;
const {id, root, owner} = require(dir + "/confirmed.json");
const line = fs.readFileSync(dir + "/events", "utf8").trim().split("\n").find(row => row.startsWith(id + "\t"));
assert.ok(line);
assert.ok(!line.includes(root) && !line.includes(owner));
const event = JSON.parse(line.split("\t")[1]);
assert.equal(event.id, eventId);
assert.deepEqual(event.data, {requestId: id});
fs.writeFileSync(dir + "/redelivery", id + ":" + JSON.stringify(event) + "\n");
JS
docker exec -i -e "$kafka_options" "$namespace-kafka" /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server 127.0.0.1:9092 \
    --topic "$topic" --property parse.key=true --property key.separator=: < "$scratch/redelivery"
# Wait for the listener group to commit the re-delivered event before checking durable state.
for ((attempt=0; attempt<20; attempt++)); do
    if "${kafka[@]}" /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server 127.0.0.1:9092 \
        --describe --group trust-ledger-merkle-root-anchor-v1 | awk -v topic="$topic" \
        '$2==topic && $4==3 && $5==3 && $6==0 { found=1 } END { exit !found }'; then
        break
    fi
    sleep 1
done
(( attempt < 20 ))
[[ "$("${sql[@]}" -c "SELECT count(*) FROM trust_root_anchor_transaction WHERE request_id = '$request_id'")" == 1 ]]
[[ "$("${sql[@]}" -c "SELECT state || ':' || (root_due_at IS NULL)::text || ':' || (signed_bytes IS NULL)::text
    FROM trust_digest_anchor_request JOIN trust_root_anchor_transaction USING (request_id) WHERE request_id = '$request_id'")" \
    == CONFIRMED:true:true ]]
"${sql[@]}" -c 'ALTER TABLE trust_root_anchor_outbox ADD CONSTRAINT synthetic_unavailable CHECK (FALSE) NOT VALID'
"${probe[@]}" atomicSubmission 503
[[ "$("${sql[@]}" -c "SELECT count(*) FROM trust_digest_anchor_request WHERE digest_sha256 = repeat('7', 64)")" == 0 ]]
"${sql[@]}" -c 'ALTER TABLE trust_root_anchor_outbox DROP CONSTRAINT synthetic_unavailable'
sleep 1
"${probe[@]}" atomicSubmission 202
private_owner="$(node -p 'require(process.argv[1]).owner' "$scratch/confirmed.json")"
root="$(node -p 'require(process.argv[1]).root' "$scratch/confirmed.json")"
for label in trust gateway; do
    docker logs "$namespace-$label" > "$scratch/$label.log" 2>&1
    if grep -Fq -e "$private_owner" -e "$root" "$scratch/$label.log"; then
        echo "Sensitive proof or owner data found in $label logs" >&2
        exit 1
    fi
done
echo "PostgreSQL atomic rollback and same-key recovery, Kafka redelivery, receipt retention, event and log privacy verified"
