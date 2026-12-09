const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { test } = require('node:test');
const { runInNewContext } = require('node:vm');
const ts = require('typescript');

const guidance = 'Increase maxOutputTokens or omit it to use the service default.';
const budgetError = () =>
  Response.json({ code: 'GROUNDED_ANSWER_BUDGET_TOO_SMALL', message: guidance }, { status: 422 });

const { outputText } = ts.transpileModule(readFileSync(join(__dirname, '../src/main.ts'), 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022, experimentalDecorators: true },
});

function createDashboard(ask, createTask) {
  const exports = {};
  const angular = {
    '@angular/core': { Component: () => (component) => component },
    '@angular/common': { CommonModule: {} },
    '@angular/forms': { FormsModule: {} },
    '@angular/platform-browser': { bootstrapApplication: async () => {} },
  };
  runInNewContext(outputText, {
    exports,
    require: (name) => angular[name],
    AbortController,
    crypto: { randomUUID },
    window: { setTimeout, clearTimeout },
    fetch: async (path, request) => {
      const body = JSON.parse(request.body);
      if (path === '/api/v1/auth/login') return Response.json({ accessToken: body.email });
      if (path === '/api/v1/tasks') return createTask(request.headers.Authorization, body);
      assert.equal(path, '/api/v1/assistant/grounded-questions');
      return ask(request.headers.Authorization, body);
    },
  });

  const dashboard = new exports.DashboardComponent();
  dashboard.loadDashboard = () => {};
  return dashboard;
}

async function signIn(dashboard, account) {
  dashboard.email = account;
  await dashboard.submitAuth();
  assert.equal(dashboard.authenticated, true);
}

test('shows the budget guidance and retries the same question using the service default', async () => {
  const requests = [];
  const replies = [
    budgetError(),
    Response.json({ content: 'Verified passage [Source document-id]' }),
  ];
  const dashboard = createDashboard((credential, body) => {
    assert.equal(credential, 'Bearer first@example.test');
    requests.push(body);
    return replies.shift();
  });
  await signIn(dashboard, 'first@example.test');

  dashboard.assistantQuestion = ' Where is the signed contract? ';
  await dashboard.askAssistant();

  assert.equal(dashboard.actionMessage, guidance);
  assert.equal(dashboard.canRetryAssistantWithDefaultBudget, true);
  dashboard.assistantQuestion = 'What is the renewal date?';
  assert.equal(dashboard.canRetryAssistantWithDefaultBudget, false);
  dashboard.assistantQuestion = 'Where is the signed contract?';

  await dashboard.askAssistant(true);
  assert.deepEqual(requests, [
    { query: 'Where is the signed contract?', maxSources: 4, maxOutputTokens: 256 },
    { query: 'Where is the signed contract?', maxSources: 4 },
  ]);
  assert.equal(dashboard.actionMessage, 'Verified passage [Source document-id]');
  assert.equal(dashboard.canRetryAssistantWithDefaultBudget, false);
});

for (const previousReply of [
  { name: 'a private answer', response: () => Response.json({ content: 'A excerpt [Source A-document]' }) },
  { name: 'a budget error', response: budgetError },
]) {
  test(`discards ${previousReply.name} from a retry started before switching accounts`, async () => {
    const retryA = Promise.withResolvers();
    const requestB = Promise.withResolvers();
    const dashboard = createDashboard((credential, body) => {
      if (credential === 'Bearer a@example.test') {
        return body.maxOutputTokens === 256 ? budgetError() : retryA.promise;
      }
      assert.equal(credential, 'Bearer b@example.test');
      return requestB.promise;
    });

    await signIn(dashboard, 'a@example.test');
    dashboard.assistantQuestion = 'Where is the signed contract?';
    await dashboard.askAssistant();
    assert.equal(dashboard.canRetryAssistantWithDefaultBudget, true);
    const previous = dashboard.askAssistant(true);
    assert.equal(dashboard.actionBusy, true);

    dashboard.signOut();
    await signIn(dashboard, 'b@example.test');
    assert.equal(dashboard.actionBusy, false);
    dashboard.assistantQuestion = 'When is the renewal?';
    const current = dashboard.askAssistant();

    retryA.resolve(previousReply.response());
    await previous;
    assert.equal(dashboard.actionBusy, true);
    assert.equal(dashboard.actionMessage, undefined);
    assert.equal(dashboard.canRetryAssistantWithDefaultBudget, false);

    requestB.resolve(Response.json({ content: 'B excerpt [Source B-document]' }));
    await current;
    assert.equal(dashboard.actionBusy, false);
    assert.equal(dashboard.actionMessage, 'B excerpt [Source B-document]');
  });
}

test('a late initial budget error cannot enable retry for a new account asking the same question', async () => {
  const requestA = Promise.withResolvers();
  const dashboard = createDashboard((credential) => {
    if (credential === 'Bearer a@example.test') return requestA.promise;
    assert.equal(credential, 'Bearer b@example.test');
    return Response.json({ content: 'B excerpt [Source B-document]' });
  });
  const query = 'Where is the signed contract?';

  await signIn(dashboard, 'a@example.test');
  dashboard.assistantQuestion = query;
  const previous = dashboard.askAssistant();

  dashboard.signOut();
  await signIn(dashboard, 'b@example.test');
  dashboard.assistantQuestion = query;
  await dashboard.askAssistant();

  requestA.resolve(budgetError());
  await previous;
  assert.equal(dashboard.canRetryAssistantWithDefaultBudget, false);
  assert.equal(dashboard.actionMessage, 'B excerpt [Source B-document]');
});

for (const status of [201, 503]) {
  test(`a prior account task reply (${status}) cannot update the current Assistant action`, async () => {
    const task = Promise.withResolvers();
    const question = Promise.withResolvers();
    const dashboard = createDashboard((credential) => {
      assert.equal(credential, 'Bearer b@example.test');
      return question.promise;
    }, (credential, body) => {
      assert.equal(credential, 'Bearer a@example.test');
      assert.equal(body.title, 'First account task');
      return task.promise;
    });

    await signIn(dashboard, 'a@example.test');
    dashboard.taskTitle = 'First account task';
    const previous = dashboard.createTask();
    assert.equal(dashboard.actionBusy, true);

    dashboard.signOut();
    await signIn(dashboard, 'b@example.test');
    dashboard.assistantQuestion = 'When is the renewal?';
    const current = dashboard.askAssistant();
    assert.equal(dashboard.actionBusy, true);

    task.resolve(Response.json(status === 201 ? { id: 'task-a' } : { code: 'TASK_UNAVAILABLE' }, { status }));
    await previous;
    assert.equal(dashboard.actionBusy, true);
    assert.equal(dashboard.actionMessage, undefined);

    question.resolve(Response.json({ content: 'B excerpt [Source B-document]' }));
    await current;
    assert.equal(dashboard.actionBusy, false);
    assert.equal(dashboard.actionMessage, 'B excerpt [Source B-document]');
  });
}
