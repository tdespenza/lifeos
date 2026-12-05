const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { test } = require('node:test');
const { runInNewContext } = require('node:vm');
const ts = require('typescript');

test('shows the budget guidance and retries the same question using the service default', async () => {
  const guidance = 'Increase maxOutputTokens or omit it to use the service default.';
  const requests = [];
  const replies = [
    Response.json({ code: 'GROUNDED_ANSWER_BUDGET_TOO_SMALL', message: guidance }, { status: 422 }),
    Response.json({ content: 'Verified passage [Source document-id]' }),
  ];
  const { outputText } = ts.transpileModule(readFileSync(join(__dirname, '../src/main.ts'), 'utf8'), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022, experimentalDecorators: true },
  });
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
    window: { setTimeout, clearTimeout },
    fetch: async (path, request) => {
      assert.equal(path, '/api/v1/assistant/grounded-questions');
      requests.push(JSON.parse(request.body));
      return replies.shift();
    },
  });

  const dashboard = new exports.DashboardComponent();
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
