#!/usr/bin/env node
/**
 * WatchAgent Virtual-DOM Layout & i18n Parity Audit Script
 * Parses Android XML layouts and strings resources in memory to verify:
 * 1) Zero hardcoded user-facing android:text / android:hint values in layouts.
 * 2) 100% key parity and format placeholder parity between values/strings.xml (EN) and values-es/strings.xml (ES).
 * 3) Expected screen containers and accessibility/OLED layout structure in :app and :wear.
 */

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');

function parseStringsXml(filePath) {
  const xml = fs.readFileSync(filePath, 'utf8');
  const map = new Map();
  const re = /<string\s+name="([^"]+)">([\s\S]*?)<\/string>/g;
  let m;
  while ((m = re.exec(xml)) !== null) {
    map.set(m[1], m[2].trim());
  }
  return map;
}

function extractPlaceholders(str) {
  const matches = str.match(/%\d+\$[sd]/g);
  return matches ? matches.slice().sort().join(',') : '';
}

function auditI18nModule(moduleName) {
  const enPath = path.join(ROOT, moduleName, 'src', 'main', 'res', 'values', 'strings.xml');
  const esPath = path.join(ROOT, moduleName, 'src', 'main', 'res', 'values-es', 'strings.xml');

  const en = parseStringsXml(enPath);
  const es = parseStringsXml(esPath);
  const errors = [];

  for (const [key, enVal] of en.entries()) {
    if (!es.has(key)) {
      errors.push(`[${moduleName}] Missing ES translation for key "${key}"`);
      continue;
    }
    const phEn = extractPlaceholders(enVal);
    const phEs = extractPlaceholders(es.get(key));
    if (phEn !== phEs) {
      errors.push(`[${moduleName}] Placeholder mismatch for "${key}": EN="${phEn}" vs ES="${phEs}"`);
    }
  }

  for (const key of es.keys()) {
    if (!en.has(key)) {
      errors.push(`[${moduleName}] Extra ES key not in default EN: "${key}"`);
    }
  }

  return { moduleName, countEn: en.size, countEs: es.size, errors };
}

function buildVirtualDomSummary(xmlContent) {
  const tags = [];
  const tagRe = /<([A-Za-z0-9_.]+)([^>]*)>/g;
  let m;
  while ((m = tagRe.exec(xmlContent)) !== null) {
    const tag = m[1];
    if (tag.startsWith('?') || tag.startsWith('!')) continue;
    const attrs = m[2];
    const idMatch = attrs.match(/android:id="@\+id\/([^"]+)"/);
    const textMatch = attrs.match(/android:text="([^"]+)"/);
    const hintMatch = attrs.match(/android:hint="([^"]+)"/);
    const heightMatch = attrs.match(/android:layout_height="([^"]+)"/);
    tags.push({
      tag,
      id: idMatch ? idMatch[1] : null,
      text: textMatch ? textMatch[1] : null,
      hint: hintMatch ? hintMatch[1] : null,
      height: heightMatch ? heightMatch[1] : null,
    });
  }
  return tags;
}

function auditLayoutsModule(moduleName, expectedIds) {
  const layoutDir = path.join(ROOT, moduleName, 'src', 'main', 'res', 'layout');
  const files = fs.readdirSync(layoutDir).filter((f) => f.endsWith('.xml'));
  const errors = [];
  const foundIds = new Set();

  for (const file of files) {
    const content = fs.readFileSync(path.join(layoutDir, file), 'utf8');
    const nodes = buildVirtualDomSummary(content);
    for (const node of nodes) {
      if (node.id) foundIds.add(node.id);
      if (node.text && !node.text.startsWith('@string/')) {
        errors.push(`[${moduleName}/${file}] Hardcoded android:text="${node.text}" on <${node.tag}>`);
      }
      if (node.hint && !node.hint.startsWith('@string/')) {
        errors.push(`[${moduleName}/${file}] Hardcoded android:hint="${node.hint}" on <${node.tag}>`);
      }
      if (moduleName === 'wear' && /Button$/.test(node.tag) && node.height && /^\d+dp$/.test(node.height)) {
        errors.push(`[${moduleName}/${file}] Fixed button height "${node.height}" on <${node.tag}> (${node.id}) risks clipping on circular screens`);
      }
    }
  }

  for (const reqId of expectedIds) {
    if (!foundIds.has(reqId)) {
      errors.push(`[${moduleName}] Expected view id "@+id/${reqId}" missing from layouts`);
    }
  }

  return { moduleName, layoutCount: files.length, nodeIdCount: foundIds.size, errors };
}

function main() {
  const i18nApp = auditI18nModule('app');
  const i18nWear = auditI18nModule('wear');

  const layoutApp = auditLayoutsModule('app', [
    'tabConnection',
    'tabPresets',
    'tabAlerts',
    'bottomNav',
    'btnDiscoverLan',
    'btnSaveSync',
    'btnToggleRelay',
  ]);
  const layoutWear = auditLayoutsModule('wear', [
    'screenHome',
    'screenPicker',
    'screenSession',
    'screenCompose',
    'screenAlerts',
    'btnNewPrompt',
    'btnModeChip',
    'btnSessionCancel',
    'cardDigest',
  ]);

  const allErrors = [
    ...i18nApp.errors,
    ...i18nWear.errors,
    ...layoutApp.errors,
    ...layoutWear.errors,
  ];

  console.log('WatchAgent UI & i18n Audit Summary');
  console.log(`- :app i18n:  EN=${i18nApp.countEn}, ES=${i18nApp.countEs}`);
  console.log(`- :wear i18n: EN=${i18nWear.countEn}, ES=${i18nWear.countEs}`);
  console.log(`- :app VDOM:  layouts=${layoutApp.layoutCount}, ids=${layoutApp.nodeIdCount}`);
  console.log(`- :wear VDOM: layouts=${layoutWear.layoutCount}, ids=${layoutWear.nodeIdCount}`);

  if (allErrors.length > 0) {
    console.error('\nAudit failed with errors:');
    for (const err of allErrors) {
      console.error(`  x ${err}`);
    }
    process.exit(1);
  }
  console.log('\nPASS: 100% i18n parity and zero hardcoded layout strings.');
}

main();
