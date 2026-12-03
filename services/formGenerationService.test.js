/**
 * formGenerationService.test.js
 * ─────────────────────────────────────────────────────────────────────────────
 * Standalone, dependency-free unit tests for the centralized Form Builder
 * Assistant logic (services/formGenerationService.js). No live GOOGLE_API_KEY
 * or network access is required — the LLM is replaced with a fake model
 * whose canned JSON response is injected per test case, so these tests
 * exercise the REAL parsing / classification / normalization / action-
 * conversion code paths deterministically and repeatably.
 *
 * Run with:  npm test   (or)   node services/formGenerationService.test.js
 * (No test framework dependency — implements a tiny assert-based runner so
 * it works with the project's current setup, which has no Jest/Mocha
 * configured.)
 * ─────────────────────────────────────────────────────────────────────────────
 */

const assert = require('assert');
const {
  FIELD_TYPES,
  parseModelJson,
  validateClassification,
  normalizeGeneratedForm,
  structureToActions,
  summarizeFormStructure,
  generateAssistantResponse,
} = require('./formGenerationService');

let passed = 0;
let failed = 0;
const failures = [];

/**
 * Register and immediately run a single test case (sync or async body),
 * capturing pass/fail without letting one failure abort the remaining suite.
 * @param {string} name - Human-readable test description
 * @param {Function} fn - Test body; throw/assert (or reject) to fail
 */
const test = async (name, fn) => {
  try {
    await fn();
    passed += 1;
    console.log(`  \u2713 ${name}`);
  } catch (err) {
    failed += 1;
    failures.push({ name, error: err.message });
    console.log(`  \u2717 ${name}`);
    console.log(`      ${err.message}`);
  }
};

/** Build a fake LangChain-style model whose invoke() resolves to a fixed JSON payload. */
const fakeModel = (jsonPayload) => ({
  invoke: async () => ({ content: JSON.stringify(jsonPayload) }),
});

/** Build a fake model whose invoke() resolves to raw (possibly malformed) text. */
const fakeModelRaw = (rawText) => ({
  invoke: async () => ({ content: rawText }),
});

const run = async () => {
  console.log('\n--- parseModelJson ---');

  await test('parses clean JSON', () => {
    const result = parseModelJson('{"a": 1}');
    assert.deepStrictEqual(result, { a: 1 });
  });

  await test('strips ```json fences', () => {
    const result = parseModelJson('```json\n{"a": 1}\n```');
    assert.deepStrictEqual(result, { a: 1 });
  });

  await test('strips bare ``` fences', () => {
    const result = parseModelJson('```\n{"a": 1}\n```');
    assert.deepStrictEqual(result, { a: 1 });
  });

  await test('extracts JSON object embedded in prose', () => {
    const result = parseModelJson('Sure! Here you go:\n{"a": 1}\nHope that helps.');
    assert.deepStrictEqual(result, { a: 1 });
  });

  await test('throws a clear error when no JSON object is present', () => {
    assert.throws(() => parseModelJson('no json here at all'), /did not return a parsable JSON object/);
  });

  console.log('\n--- validateClassification ---');

  await test('honors a valid declared "chat" intent with no sections', () => {
    assert.strictEqual(validateClassification({ intent: 'chat', reply: 'Hi there!' }), 'chat');
  });

  await test('honors a valid declared "build_form" intent', () => {
    assert.strictEqual(validateClassification({ intent: 'build_form', sections: [] }), 'build_form');
  });

  await test('honors a valid declared "edit_form" intent', () => {
    assert.strictEqual(validateClassification({ intent: 'edit_form' }), 'edit_form');
  });

  await test('overrides "chat" -> "build_form" if sections were produced anyway (defensive repair)', () => {
    const result = validateClassification({ intent: 'chat', sections: [{ title: 'X', fields: [{ label: 'Y' }] }] });
    assert.strictEqual(result, 'build_form');
  });

  await test('falls back to "chat" when intent is missing and no sections are present', () => {
    assert.strictEqual(validateClassification({ reply: 'hello' }), 'chat');
  });

  await test('falls back to "build_form" when intent is missing but sections are present', () => {
    assert.strictEqual(validateClassification({ sections: [{ title: 'X', fields: [{ label: 'Y' }] }] }), 'build_form');
  });

  await test('falls back safely on a garbage/unknown intent string', () => {
    assert.strictEqual(validateClassification({ intent: 'do_something_weird', reply: 'hi' }), 'chat');
  });

  console.log('\n--- normalizeGeneratedForm ---');

  await test('drops sections with zero valid fields (prevents empty sections)', () => {
    const result = normalizeGeneratedForm({
      title: 'T', description: 'D',
      sections: [
        { title: 'Empty Section', fields: [] },
        { title: 'Real Section', fields: [{ label: 'Name', type: 'text' }] },
      ],
    });
    assert.strictEqual(result.sections.length, 1);
    assert.strictEqual(result.sections[0].title, 'Real Section');
  });

  await test('merges duplicate section titles case-insensitively and de-dupes fields', () => {
    const result = normalizeGeneratedForm({
      title: 'T', description: 'D',
      sections: [
        { title: 'Personal Information', fields: [{ label: 'Full Name', type: 'text' }] },
        { title: 'personal information', fields: [{ label: 'Full Name', type: 'text' }, { label: 'DOB', type: 'date' }] },
      ],
    });
    assert.strictEqual(result.sections.length, 1);
    assert.strictEqual(result.sections[0].fields.length, 2);
    assert.deepStrictEqual(result.sections[0].fields.map((f) => f.label), ['Full Name', 'DOB']);
  });

  await test('keeps a legitimate single-field section intact (normalizer favors no data loss)', () => {
    const result = normalizeGeneratedForm({
      title: 'T', description: 'D',
      sections: [{ title: 'Signature', fields: [{ label: 'Signature', type: 'signature' }] }],
    });
    assert.strictEqual(result.sections.length, 1);
    assert.strictEqual(result.sections[0].fields.length, 1);
  });

  await test('falls back to "text" for an unrecognized/hallucinated field type', () => {
    const result = normalizeGeneratedForm({
      sections: [{ title: 'S', fields: [{ label: 'Weird', type: 'not_a_real_type' }] }],
    });
    assert.strictEqual(result.sections[0].fields[0].type, 'text');
  });

  await test('accepts every officially supported field type unchanged', () => {
    const sections = [{ title: 'S', fields: FIELD_TYPES.map((t, i) => ({ label: `Field ${i}`, type: t })) }];
    const result = normalizeGeneratedForm({ sections });
    result.sections[0].fields.forEach((f, i) => assert.strictEqual(f.type, FIELD_TYPES[i]));
  });

  await test('ignores fields with missing/blank labels', () => {
    const result = normalizeGeneratedForm({
      sections: [{ title: 'S', fields: [{ label: '   ', type: 'text' }, { label: 'Valid', type: 'text' }] }],
    });
    assert.strictEqual(result.sections[0].fields.length, 1);
    assert.strictEqual(result.sections[0].fields[0].label, 'Valid');
  });

  await test('produces zero sections (not a fabricated placeholder) when the AI returns nothing usable', () => {
    const result = normalizeGeneratedForm({});
    assert.strictEqual(result.sections.length, 0);
  });

  await test('preserves section order exactly as provided (important for document/image extraction)', () => {
    const result = normalizeGeneratedForm({
      sections: [
        { title: 'Section A', fields: [{ label: 'F1', type: 'text' }] },
        { title: 'Section B', fields: [{ label: 'F2', type: 'text' }] },
        { title: 'Section C', fields: [{ label: 'F3', type: 'text' }] },
      ],
    });
    assert.deepStrictEqual(result.sections.map((s) => s.title), ['Section A', 'Section B', 'Section C']);
  });

  console.log('\n--- structureToActions ---');

  await test('emits update_title/update_description before section actions', () => {
    const actions = structureToActions({ title: 'My Form', description: 'Desc', sections: [{ title: 'S', fields: [] }] });
    assert.strictEqual(actions[0].type, 'update_title');
    assert.strictEqual(actions[1].type, 'update_description');
  });

  await test('reuses existing empty placeholder sections via update_section_title instead of duplicating', () => {
    const existingSections = [{ title: 'Untitled Section', fields: [] }];
    const actions = structureToActions(
      { title: 'T', description: 'D', sections: [{ title: 'Personal Info', fields: [{ label: 'Name', type: 'text' }] }] },
      existingSections,
    );
    const sectionActions = actions.filter((a) => a.type === 'add_section' || a.type === 'update_section_title');
    assert.strictEqual(sectionActions.length, 1);
    assert.strictEqual(sectionActions[0].type, 'update_section_title');
  });

  await test('adds new sections (not update) when existing sections already have fields', () => {
    const existingSections = [{ title: 'Existing', fields: [{ label: 'X' }] }];
    const actions = structureToActions(
      { title: 'T', description: 'D', sections: [{ title: 'New Section', fields: [{ label: 'Name', type: 'text' }] }] },
      existingSections,
    );
    const sectionActions = actions.filter((a) => a.type === 'add_section' || a.type === 'update_section_title');
    assert.strictEqual(sectionActions[0].type, 'add_section');
  });

  await test('every add_field action carries the correct sectionIndex matching its section position', () => {
    const actions = structureToActions({
      title: 'T', description: 'D',
      sections: [
        { title: 'S0', fields: [{ label: 'A', type: 'text' }] },
        { title: 'S1', fields: [{ label: 'B', type: 'text' }, { label: 'C', type: 'text' }] },
      ],
    });
    const fieldActions = actions.filter((a) => a.type === 'add_field');
    assert.strictEqual(fieldActions[0].sectionIndex, 0);
    assert.strictEqual(fieldActions[1].sectionIndex, 1);
    assert.strictEqual(fieldActions[2].sectionIndex, 1);
  });

  console.log('\n--- summarizeFormStructure ---');

  await test('returns a friendly placeholder for an empty/undefined form', () => {
    assert.strictEqual(summarizeFormStructure(undefined), 'No sections yet.');
    assert.strictEqual(summarizeFormStructure([]), 'No sections yet.');
  });

  await test('serializes sections/fields as JSON including index and validation/options when present', () => {
    const summary = summarizeFormStructure([
      { title: 'S', fields: [{ label: 'F', type: 'dropdown', required: true, options: ['A', 'B'] }] },
    ]);
    const parsed = JSON.parse(summary);
    assert.strictEqual(parsed[0].sectionIndex, 0);
    assert.deepStrictEqual(parsed[0].fields[0].options, ['A', 'B']);
  });

  console.log('\n--- generateAssistantResponse: intent = chat (regression guard for "Hi") ---');

  await test('"Hi" classified as chat produces zero actions and no fabricated form', async () => {
    const model = fakeModel({ intent: 'chat', reply: 'Hi! How can I help you build your form today?' });
    const result = await generateAssistantResponse({ model, mode: 'text', userInput: 'Hi', existingSections: [] });
    assert.strictEqual(result.intent, 'chat');
    assert.strictEqual(result.actions.length, 0);
    assert.ok(result.reply.length > 0);
  });

  await test('"thanks!" classified as chat produces zero actions', async () => {
    const model = fakeModel({ intent: 'chat', reply: "You're welcome!" });
    const result = await generateAssistantResponse({ model, mode: 'text', userInput: 'thanks!', existingSections: [] });
    assert.strictEqual(result.intent, 'chat');
    assert.deepStrictEqual(result.actions, []);
  });

  console.log('\n--- generateAssistantResponse: intent = build_form (vague prompt reliability) ---');

  await test('vague prompt build_form response is normalized into grouped section/field actions', async () => {
    const model = fakeModel({
      intent: 'build_form',
      reply: "I've built your job application form.",
      title: 'Job Application',
      description: 'Apply for a position',
      sections: [
        { title: 'Personal Information', fields: [{ label: 'Full Name', type: 'text', required: true }, { label: 'Email', type: 'email', required: true }] },
        { title: 'Employment History', fields: [{ label: 'Previous Employer', type: 'text', required: false }] },
      ],
    });
    const result = await generateAssistantResponse({ model, mode: 'text', userInput: 'make a job application form', existingSections: [] });
    assert.strictEqual(result.intent, 'build_form');
    assert.strictEqual(result.title, 'Job Application');
    const sectionActions = result.actions.filter((a) => a.type === 'add_section');
    assert.strictEqual(sectionActions.length, 2);
    const fieldActions = result.actions.filter((a) => a.type === 'add_field');
    assert.strictEqual(fieldActions.length, 3);
  });

  await test('build_form response with a duplicate/empty section is silently cleaned up before reaching the client', async () => {
    const model = fakeModel({
      intent: 'build_form',
      title: 'Contact Us',
      sections: [
        { title: 'Contact Details', fields: [{ label: 'Email', type: 'email' }] },
        { title: 'contact details', fields: [{ label: 'Phone', type: 'phone' }] },
        { title: 'Empty One', fields: [] },
      ],
    });
    const result = await generateAssistantResponse({ model, mode: 'text', userInput: 'contact form', existingSections: [] });
    const sectionActions = result.actions.filter((a) => a.type === 'add_section');
    assert.strictEqual(sectionActions.length, 1, 'duplicate + empty sections must collapse to exactly one');
    const fieldActions = result.actions.filter((a) => a.type === 'add_field');
    assert.strictEqual(fieldActions.length, 2, 'fields from the duplicate section must be merged in, not lost');
  });

  console.log('\n--- generateAssistantResponse: intent = edit_form (must not build a new form) ---');

  await test('edit_form intent returns no actions, deferring to the tool-calling flow', async () => {
    const model = fakeModel({ intent: 'edit_form', reply: 'Sure, adding that field now.' });
    const result = await generateAssistantResponse({
      model, mode: 'text', userInput: 'add a phone number field to the contact section',
      existingSections: [{ title: 'Contact', fields: [{ label: 'Email' }] }],
    });
    assert.strictEqual(result.intent, 'edit_form');
    assert.deepStrictEqual(result.actions, []);
  });

  console.log('\n--- generateAssistantResponse: document mode (image-per-section reliability) ---');

  await test('document mode with multiple images preserves one-section-per-image structure and order', async () => {
    const model = fakeModel({
      intent: 'build_form',
      title: 'Multi-Screen Form',
      sections: [
        { title: 'Screen 1: Login', fields: [{ label: 'Username', type: 'text' }, { label: 'Password', type: 'password' }] },
        { title: 'Screen 2: Profile', fields: [{ label: 'Bio', type: 'textarea' }] },
      ],
    });
    const docImages = [
      { mimetype: 'image/png', base64: 'AAA', name: 'screen1.png' },
      { mimetype: 'image/png', base64: 'BBB', name: 'screen2.png' },
    ];
    const result = await generateAssistantResponse({ model, mode: 'document', userInput: 'build this', docImages, existingSections: [] });
    assert.strictEqual(result.intent, 'build_form');
    const sectionActions = result.actions.filter((a) => a.type === 'add_section');
    assert.deepStrictEqual(sectionActions.map((a) => a.title), ['Screen 1: Login', 'Screen 2: Profile']);
  });

  await test('document mode passes each extracted image as a distinct multimodal content part', async () => {
    let capturedMessages;
    const model = {
      invoke: async (messages) => {
        capturedMessages = messages;
        return { content: JSON.stringify({ intent: 'build_form', sections: [{ title: 'S', fields: [{ label: 'F', type: 'text' }] }] }) };
      },
    };
    const docImages = [
      { mimetype: 'image/png', base64: 'AAA', name: 'a.png' },
      { mimetype: 'image/jpeg', base64: 'BBB', name: 'b.jpg' },
    ];
    await generateAssistantResponse({ model, mode: 'document', userInput: 'build this', docImages, existingSections: [] });
    const parts = capturedMessages[0].content;
    const imageParts = parts.filter((p) => p.type === 'image_url');
    assert.strictEqual(imageParts.length, 2);
    assert.ok(imageParts[0].image_url.url.startsWith('data:image/png;base64,'));
    assert.ok(imageParts[1].image_url.url.startsWith('data:image/jpeg;base64,'));
  });

  console.log('\n--- generateAssistantResponse: resilience ---');

  await test('malformed JSON from the model surfaces a clear, catchable error (caller can fall back)', async () => {
    const model = fakeModelRaw('I cannot comply with that request.');
    await assert.rejects(
      () => generateAssistantResponse({ model, mode: 'text', userInput: 'anything', existingSections: [] }),
      /did not return a parsable JSON object/,
    );
  });

  await test('build_form response wrapped in markdown fences still parses correctly', async () => {
    const model = fakeModelRaw('```json\n{"intent":"build_form","title":"T","sections":[{"title":"S","fields":[{"label":"F","type":"text"}]}]}\n```');
    const result = await generateAssistantResponse({ model, mode: 'text', userInput: 'x', existingSections: [] });
    assert.strictEqual(result.intent, 'build_form');
    assert.strictEqual(result.title, 'T');
  });

  await test('rejects when invoke() is missing (defensive input validation on the model dependency)', async () => {
    await assert.rejects(
      () => generateAssistantResponse({ model: {}, mode: 'text', userInput: 'x' }),
      /requires a model with an invoke\(\) method/,
    );
  });

  console.log(`\n${passed} passed, ${failed} failed\n`);
  if (failed > 0) {
    console.log('Failures:');
    failures.forEach((f) => console.log(`  - ${f.name}: ${f.error}`));
    process.exitCode = 1;
  }
};

run();
