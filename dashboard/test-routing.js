#!/usr/bin/env node
/**
 * Extracts decideRoute() from dashboard/flows.json and checks topic-based routing.
 * Also simulates the side-effect rules the ui_template applies per route.
 * Run: node dashboard/test-routing.js
 */
'use strict';

const fs = require('fs');
const path = require('path');

const flowsPath = path.join(__dirname, 'flows.json');
const flows = JSON.parse(fs.readFileSync(flowsPath, 'utf8'));

const tpl = flows.find((n) => n.id === 'dashboard-tpl');
if (!tpl || !tpl.format) {
  fail('dashboard-tpl node with format not found');
}

const start = tpl.format.indexOf('/* === ROUTING (testable) === */');
const end = tpl.format.indexOf('/* === END ROUTING === */');
if (start < 0 || end < 0 || end <= start) {
  fail('ROUTING markers not found in ui_template');
}

const routingSrc = tpl.format.slice(start, end + '/* === END ROUTING === */'.length);
// Evaluate only the pure decideRoute function
const decideRoute = (new Function(
  `${routingSrc}; return decideRoute;`
))();

const FH = ['1', '5', '10', '30', '60'];

function simulate(topic, payload) {
  const state = {
    alerts: [],
    toasts: [],
    scores: [],
    lastF: [null, null, null, null, null],
    gauge: null,
    telemetryHits: 0,
  };
  const route = decideRoute(topic, payload);
  if (route === 'forecast') {
    applyForecast(payload, state);
  } else if (route === 'alert') {
    applyAlert(payload, state);
  } else if (route === 'telemetry') {
    applyTelemetry(payload, state);
  }
  return { route, state };
}

function applyForecast(d, state) {
  if (d.forecasts) {
    for (let i = 0; i < 5; i++) {
      const f = d.forecasts[FH[i]];
      if (f && f.temperatureC != null) state.lastF[i] = f.temperatureC;
    }
  }
}

function applyAlert(d, state) {
  const s = d.modelScore != null ? d.modelScore : d.anomalyScore != null ? d.anomalyScore : 0;
  let sev = d.alertStatus || d.currentStatus || d.severity || 'INFO';
  if (sev === 'NORMAL') sev = 'INFO';
  let rs = '';
  if (Array.isArray(d.reasons) && d.reasons.length > 0) rs = d.reasons.join('; ');
  else rs = d.reason || d.detector || '';
  if (d.forecasts) applyForecast(d, state);
  state.scores.push(s);
  state.alerts.unshift({ sev, machine: d.machineId || '?', reason: rs });
  if (sev === 'CRITICAL' || sev === 'WARNING') {
    state.toasts.push(sev);
  }
}

function applyTelemetry(d, state) {
  state.telemetryHits += 1;
  state.gauge =
    d.processTemperature || d.process_temp_k || d.statorWinding || 0;
}

function assert(cond, msg) {
  if (!cond) fail(msg);
}

function fail(msg) {
  console.error('FAIL:', msg);
  process.exit(1);
}

// --- forecasts/<id>: forecast lines only, no alert/toast/score ---
{
  const forecastPayload = {
    schemaVersion: 1,
    machineId: 'motor-01',
    anomalyScore: null,
    statisticalAnomaly: null,
    alertStatus: undefined,
    forecasts: {
      '1': { horizonSeconds: 1, temperatureC: 71.2 },
      '5': { horizonSeconds: 5, temperatureC: 72.0 },
      '10': { horizonSeconds: 10, temperatureC: 73.1 },
      '30': { horizonSeconds: 30, temperatureC: 75.0 },
      '60': { horizonSeconds: 60, temperatureC: 78.4 },
    },
  };
  const { route, state } = simulate('forecasts/motor-01', forecastPayload);
  assert(route === 'forecast', 'forecast topic should route to forecast');
  assert(state.alerts.length === 0, 'forecast must not create alert rows');
  assert(state.toasts.length === 0, 'forecast must not toast');
  assert(state.scores.length === 0, 'forecast must not add score points');
  assert(state.lastF[0] === 71.2, 'forecast should update +1s line');
  assert(state.lastF[4] === 78.4, 'forecast should update +60s line');
}

// --- alerts/<id> WARNING: alert row + toast + score ---
{
  const alertPayload = {
    machineId: 'motor-02',
    sensorType: 'temperature',
    modelScore: 0.72,
    ruleStatus: 'WARNING',
    alertStatus: 'WARNING',
    reasons: ['Temp exceeded warning threshold (80°C)'],
  };
  const { route, state } = simulate('alerts/motor-02', alertPayload);
  assert(route === 'alert', 'alerts topic should route to alert');
  assert(state.alerts.length === 1, 'WARNING should create an alert row');
  assert(state.alerts[0].sev === 'WARNING', 'severity should be WARNING');
  assert(state.toasts.length === 1 && state.toasts[0] === 'WARNING', 'WARNING should toast');
  assert(state.scores.length === 1 && state.scores[0] === 0.72, 'WARNING should add score');
}

// --- alerts SAFE: no toast (same as today) ---
{
  const { state } = simulate('alerts/motor-01', {
    machineId: 'motor-01',
    modelScore: 0.1,
    alertStatus: 'SAFE',
    reasons: [],
  });
  assert(state.toasts.length === 0, 'SAFE must not toast');
  assert(state.alerts.length === 1, 'SAFE still records an alert history row');
}

// --- sensors/.../telemetry: gauge/chart state ---
{
  const { route, state } = simulate('sensors/motor-01/telemetry', {
    machineId: 'motor-01',
    airTemperature: 30,
    processTemperature: 88.5,
    rotationalSpeed: 3000,
    torque: 40,
  });
  assert(route === 'telemetry', 'telemetry topic should route to telemetry');
  assert(state.telemetryHits === 1, 'telemetry should update chart state');
  assert(state.gauge === 88.5, 'telemetry should update gauge from process temp');
  assert(state.alerts.length === 0, 'telemetry must not create alerts');
}

// --- alerts-topic message that also carries forecasts (demo shape) ---
{
  const { route, state } = simulate('alerts/motor-01', {
    machineId: 'motor-01',
    anomalyScore: 0.55,
    modelScore: 0.55,
    alertStatus: 'WARNING',
    currentStatus: 'WARNING',
    reasons: ['demo'],
    forecasts: { '1': { temperatureC: 90 }, '5': { temperatureC: 91 } },
  });
  assert(route === 'alert', 'alerts topic with forecasts still routes to alert');
  assert(state.alerts.length === 1, 'demo-shaped alert creates a row');
  assert(state.lastF[0] === 90, 'alerts with forecasts still update forecast lines');
}

// --- generators still disabled ---
const injects = flows.filter((n) => n.id === 'sim-inject' || n.id === 'sim-alert-inject');
assert(injects.length === 2, 'expected both demo inject nodes');
injects.forEach((n) => assert(n.d === true, `${n.id} must remain disabled (d:true)`));

// --- credentials only in flows_cred.json ---
const broker = flows.find((n) => n.id === 'mhd-broker-cfg');
assert(broker, 'broker config missing');
assert(!Object.prototype.hasOwnProperty.call(broker, 'credentials'),
  'flows.json must not embed inline credentials');
assert(broker.clientid === '', 'broker clientid should be empty for auto-generate');

const cred = JSON.parse(fs.readFileSync(path.join(__dirname, 'flows_cred.json'), 'utf8'));
assert(cred['mhd-broker-cfg'], 'flows_cred.json must key credentials by mhd-broker-cfg');

console.log('OK: topic routing, SAFE no-toast, telemetry, credentials, generators disabled');
process.exit(0);
