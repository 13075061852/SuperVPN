import fs from 'node:fs/promises';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { gunzipSync } from 'node:zlib';
import { parse } from 'yaml';
import { digest, nativeFiles, stage, verifyStage } from './stage-native.mjs';

export function checkFeed(pkg) {
  const [feed, ...extra] = pkg.build.publish ?? [];
  if (extra.length || feed?.provider !== 'github' || feed.owner !== '13075061852' ||
      feed.repo !== 'SuperVPN' || feed.private || feed.token) throw new Error('Unexpected/private update feed');
  if (!pkg.scripts['dist:ci'].includes('--prepackaged output/native-stage') || pkg.build.nsis.packElevateHelper !== false) {
    throw new Error('NSIS must use only the verified native staging area');
  }
  return `${feed.owner}/${feed.repo}`;
}

export async function verifyInstaller(directory, version) {
  const expected = `SuperVPN-Setup-${version}.exe`;
  const metadata = parse(await fs.readFile(path.join(directory, 'latest.yml'), 'utf8'));
  if (metadata.version !== version || metadata.path !== expected) throw new Error('Release version/path mismatch');
  const installer = path.join(directory, expected);
  const header = await fs.open(installer, 'r');
  try {
    const magic = Buffer.alloc(2);
    await header.read(magic, 0, 2, 0);
    if (magic.toString() !== 'MZ') throw new Error('Invalid installer');
  } finally { await header.close(); }
  if (await digest(installer, 'sha512') !== metadata.sha512) throw new Error('Installer hash mismatch');
  const bytes = (await fs.stat(installer)).size;
  const [file, ...extra] = metadata.files ?? [];
  if (extra.length || file?.url !== expected || file.sha512 !== metadata.sha512 || file.size !== bytes) {
    throw new Error('Update file metadata mismatch');
  }
  const data = await fs.readFile(installer + '.blockmap');
  const blockmap = JSON.parse(gunzipSync(data, { maxOutputLength: 32 * 1024 * 1024 }));
  const [map] = blockmap.files ?? [];
  if (blockmap.version !== '2' || blockmap.files?.length !== 1 || map.offset !== 0 ||
      !Array.isArray(map.sizes) || !Array.isArray(map.checksums) ||
      map.sizes.length !== map.checksums.length || map.sizes.some(n => !Number.isSafeInteger(n) || n <= 0) ||
      map.sizes.reduce((sum, n) => sum + n, 0) !== bytes) throw new Error('Invalid installer blockmap');
  return { version, installer: expected, bytes, sha512Verified: true };
}

if (import.meta.main ?? (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href)) {
  const directory = path.resolve(process.argv[2] || 'release');
  const pkg = JSON.parse(await fs.readFile(new URL('../package.json', import.meta.url), 'utf8'));
  const updateFeed = checkFeed(pkg);
  const report = await verifyInstaller(directory, pkg.version);
  await verifyStage(stage, await nativeFiles());
  console.log(JSON.stringify({ ...report, updateFeed, nativeStageVerified: true, privateDataExcluded: true }));
}
