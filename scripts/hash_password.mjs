#!/usr/bin/env node
import { pathToFileURL } from 'node:url';

function toBase64(bytes) {
  return Buffer.from(bytes).toString('base64');
}

function randomHex(byteLength) {
  const buf = new Uint8Array(byteLength);
  crypto.getRandomValues(buf);
  return Buffer.from(buf).toString('hex');
}

export async function hashPassword(password, iterations = 100000, saltBytes = null) {
  const salt = saltBytes ? new Uint8Array(saltBytes) : crypto.getRandomValues(new Uint8Array(16));
  const keyMaterial = await crypto.subtle.importKey(
    'raw',
    new TextEncoder().encode(password),
    'PBKDF2',
    false,
    ['deriveBits']
  );
  const derived = await crypto.subtle.deriveBits(
    { name: 'PBKDF2', hash: 'SHA-256', salt, iterations },
    keyMaterial,
    256
  );
  return `pbkdf2_sha256$${iterations}$${toBase64(salt)}$${toBase64(new Uint8Array(derived))}`;
}

if (import.meta.url === pathToFileURL(process.argv[1] || '').href) {
  const password = process.argv[2];
  if (!password || password.length < 8) {
    console.error('Использование: node scripts/hash_password.mjs "<пароль_минимум_8_символов>"');
    process.exit(1);
  }
  const hash = await hashPassword(password);
  console.log(`PANEL_PASSWORD_HASH=${hash}`);
  console.log(`SESSION_SIGNING_KEY=${randomHex(32)}`);
  console.log(`AGENT_SHARED_SECRET=${randomHex(32)}`);
  console.log(`LAMBDA_SECRET=${randomHex(32)}`);
}
