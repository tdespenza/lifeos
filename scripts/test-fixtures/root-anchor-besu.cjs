const assert = require("node:assert/strict");
const fs = require("node:fs");
const http = require("node:http");
const { setTimeout: delay } = require("node:timers/promises");
const { Contract, ContractFactory, JsonRpcProvider, Wallet, ZeroHash } = require("ethers");
const solc = require("solc");

const besu = "http://127.0.0.1:8545";
const provider = new JsonRpcProvider(besu, 1337, { cacheTimeout: -1, batchMaxCount: 1 });
const deployer = new Wallet("0x" + "2".padStart(64, "0"), provider);
const signer = new Wallet("0x" + "3".padStart(64, "0"), provider);
const owner = "20000000-0000-0000-0000-000000000001";
const other = "20000000-0000-0000-0000-000000000002";
const session = "21000000-0000-0000-0000-000000000001";
const path = "/api/v1/trust/merkle-root-anchors";
const traceId = "deadbeef000000000000000000000001";

async function eventually(check, label, attempts = 120) {
    for (let attempt = 0; attempt < attempts; attempt++) {
        try {
            const result = await check();
            if (result) return result;
        } catch (error) {
            if (error.code === "ERR_ASSERTION") throw error;
        }
        await delay(500);
    }
    throw new Error("Timed out waiting for " + label);
}

async function deploy() {
    await eventually(async () => {
        const response = await fetch(besu, { method: "POST", headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "eth_blockNumber", params: [] }),
            signal: AbortSignal.timeout(1000) });
        return Number((await response.json()).result) > 0;
    }, "Besu block production");
    const source = fs.readFileSync("/fixture/AnchorRegistry.sol", "utf8");
    const compiler = JSON.parse(solc.compile(JSON.stringify({
        language: "Solidity",
        sources: { "AnchorRegistry.sol": { content: source } },
        settings: { evmVersion: "london", outputSelection: { "*": { "*": ["abi", "evm.bytecode.object"] } } },
    })));
    assert.deepEqual((compiler.errors ?? []).filter((item) => item.severity === "error"), []);
    const compiled = compiler.contracts["AnchorRegistry.sol"].AnchorRegistry;
    const contract = await new ContractFactory(compiled.abi, compiled.evm.bytecode.object, deployer).deploy();
    const deployment = await eventually(() => provider.getTransactionReceipt(contract.deploymentTransaction().hash),
        "contract deployment receipt");
    assert.equal(deployment.status, 1);
    fs.writeFileSync("/data/contract.json", JSON.stringify({ address: await contract.getAddress(), abi: compiled.abi }));

    const rejected = await contract.anchorRoot(ZeroHash, { gasLimit: 120000 });
    const receipt = await eventually(() => provider.getTransactionReceipt(rejected.hash), "zero-root revert receipt");
    assert.equal(receipt.status, 0);
    console.log("Solidity deployment and zero-root revert verified");
}

function fixtures() {
    http.createServer(async (req, res) => {
        res.setHeader("Content-Type", "application/json");
        if (req.url === "/api/v1/auth/validate") {
            const account = { "Bearer synthetic-owner": owner, "Bearer synthetic-other": other }[
                req.headers.authorization];
            if (!account) {
                res.writeHead(401).end("{}");
                return;
            }
            res.end(JSON.stringify({ accountId: account, sessionId: session, authenticationMethod: "password",
                accessTokenProof: "c".repeat(64) }));
        } else if (req.url === "/api/v1/internal/authorization/decisions") {
            const parts = [];
            for await (const chunk of req) parts.push(chunk);
            const action = JSON.parse(Buffer.concat(parts)).action;
            const outcome = ["trust:merkle-proof-create", "trust:anchor-create", "trust:credential-verify"]
                .includes(action) ? "ALLOW" : "DENY";
            res.end(JSON.stringify({ outcome, reasonCode: outcome + "ED", policyVersion: "v2",
                expiresAt: new Date(Date.now() + 60_000).toISOString() }));
        } else {
            res.writeHead(404).end("{}");
        }
    }).listen(8081, "127.0.0.1");

    const sent = [];
    const traces = new Set();
    http.createServer(async (req, res) => {
        try {
            const parts = [];
            for await (const chunk of req) parts.push(chunk);
            const body = Buffer.concat(parts);
            const command = JSON.parse(body);
            if (req.headers.traceparent) traces.add(req.headers.traceparent.split("-")[1]);
            if (command.method === "eth_sendRawTransaction") {
                sent.push(command.params[0]);
                fs.writeFileSync("/data/broadcasts.json", JSON.stringify({
                    count: sent.length, firstTwoIdentical: sent[0] === sent[1], trace: traces.has(traceId),
                }));
                // First attempt is lost before forwarding. The retry reaches Besu but its reply is lost.
                if (sent.length === 1) return;
            }
            const upstream = await fetch(besu, { method: "POST", body, headers: { "Content-Type": "application/json" },
                signal: AbortSignal.timeout(5000) });
            const response = await upstream.text();
            if (command.method === "eth_sendRawTransaction" && sent.length === 2) {
                assert.ok(JSON.parse(response).result);
                return;
            }
            res.writeHead(upstream.status, { "Content-Type": "application/json" }).end(response);
        } catch (error) {
            res.writeHead(502).end();
        }
    }).listen(8546, "127.0.0.1");
}

function api(route, { token = "synthetic-owner", method = "GET", body, key } = {}) {
    const headers = { "Content-Type": "application/json", traceparent: "00-" + traceId + "-deadbeef00000001-01" };
    if (token) headers.Authorization = "Bearer " + token;
    if (key) headers["Idempotency-Key"] = key;
    return fetch("http://127.0.0.1:8080" + route, { method, body: JSON.stringify(body), headers,
        signal: AbortSignal.timeout(5000) });
}

async function atomicSubmission(expected) {
    const response = await api(path, { method: "POST", key: "synthetic-outbox-rollback", body: { root: "7".repeat(64) } });
    assert.equal(response.status, Number(expected));
    const body = await response.json();
    if (expected === "503") {
        assert.equal(body.code, "ANCHOR_UNAVAILABLE");
        assert.equal(body.detail, "The service could not accept the Merkle root anchor submission");
        assert.equal(response.headers.get("retry-after"), "1");
        assert.equal(response.headers.get("location"), null);
        assert.equal(body.trackingId, undefined);
    } else {
        assert.match(body.trackingId, /^[0-9a-f-]{36}$/);
        assert.equal(response.headers.get("location"), path + "/" + body.trackingId);
    }
}

async function verify() {
    const { address, abi } = JSON.parse(fs.readFileSync("/data/contract.json"));
    const contract = new Contract(address, abi, provider);
    const proofs = await eventually(async () => {
        const response = await api("/api/v1/trust/merkle-proofs", { method: "POST",
            body: { documentDigests: ["4".repeat(64), "5".repeat(64)] } });
        return response.ok ? response.json() : null;
    }, "gateway, Trust Ledger and Identity authorization");
    const root = proofs.root;
    const startNonce = await provider.getTransactionCount(signer.address);
    const create = (key, value = root) => api(path, { method: "POST", key, body: { root: value } });

    const first = await Promise.all(Array.from({ length: 6 }, () => create("integration-key")));
    assert.ok(first.every((response) => response.status === 202));
    const ids = await Promise.all(first.map((response) => response.json()));
    const id = ids[0].trackingId;
    const location = path + "/" + id;
    assert.ok(first.every((response) => response.headers.get("location") === location));
    assert.ok(ids.every((row) => row.trackingId === id));
    assert.ok(ids.some((row) => row.state === "PENDING"));

    const changed = await create("integration-key", "6".repeat(64));
    assert.equal(changed.status, 409);
    const missing = await api(path + "/00000000-0000-0000-0000-000000000000");
    const crossOwner = await api(location, { token: "synthetic-other" });
    assert.equal(crossOwner.status, 404);
    assert.equal(await crossOwner.text(), await missing.text());
    assert.equal((await api(location, { token: "" })).status, 401);

    async function confirmedAt(url) {
        return eventually(async () => {
            const response = await api(url);
            assert.equal(response.status, 200);
            const status = await response.json();
            assert.notEqual(status.state, "FAILED");
            return status.state === "CONFIRMED" ? status : null;
        }, "canonical receipt and confirmation depth");
    }
    const status = await confirmedAt(location);
    assert.equal(status.chainId, 1337);
    assert.equal(status.confirmationDepth, 3);
    assert.ok(await provider.getBlockNumber() >= status.blockNumber + status.confirmationDepth - 1);
    const transaction = await provider.getTransaction(status.transactionHash);
    assert.equal(transaction.from, signer.address);
    assert.equal(transaction.to, address);
    assert.equal(transaction.data, contract.interface.encodeFunctionData("anchorRoot", ["0x" + root]));
    assert.equal((await provider.getTransactionReceipt(status.transactionHash)).blockHash, status.blockHash);
    assert.equal(await contract.isAnchored("0x" + root), true);
    const timestamp = await contract.anchoredAt("0x" + root);
    const inclusion = await provider.getBlock(status.blockHash);
    assert.equal(timestamp, BigInt(inclusion.timestamp));
    assert.equal(await provider.getTransactionCount(signer.address), startNonce + 1);
    const broadcast = JSON.parse(fs.readFileSync("/data/broadcasts.json"));
    assert.deepEqual(broadcast, { count: 2, firstTwoIdentical: true, trace: true });

    const duplicate = await create("integration-other-key");
    assert.equal(duplicate.status, 202);
    const second = await confirmedAt(duplicate.headers.get("location"));
    assert.notEqual(second.trackingId, id);
    assert.notEqual(second.transactionHash, status.transactionHash);
    assert.equal((await provider.getTransactionReceipt(second.transactionHash)).logs.length, 0);
    assert.equal(await contract.anchoredAt("0x" + root), timestamp);
    fs.writeFileSync("/data/confirmed.json", JSON.stringify({ id, root, owner }));
    console.log("Gateway authorization, concurrent reservation, two lost replies, exact bytes, depth, first block timestamp and duplicate root verified");
}

const action = { deploy, fixtures, verify, atomicSubmission }[process.argv[2]];
assert.ok(action);
Promise.resolve(action(process.argv[3])).catch((error) => { console.error(error); process.exitCode = 1; }).finally(() => provider.destroy());
