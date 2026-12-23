import { createHash, randomBytes, X509Certificate } from "node:crypto";
import { mkdir, readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { z } from "zod";

const credentials = z.object({
  cert: z.string(),
  key: z.string(),
  token: z.string().regex(/^[a-zA-Z0-9_-]{22}$/),
});
export type Identity = z.infer<typeof credentials>;

export async function loadIdentity(dir: string): Promise<Identity> {
  const file = join(dir, "identity.json");
  try {
    return credentials.parse(JSON.parse(await readFile(file, "utf8")));
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") {
      // A parse error might contain a fragment of the private key.
      throw new Error(`Cannot read identity at ${file}`);
    }
  }

  await mkdir(dir, { recursive: true, mode: 0o700 });
  const { generate } = await import("selfsigned");
  const pair = await generate([{ name: "commonName", value: "aDrive" }], {
    keyType: "ec",
    curve: "P-256",
    algorithm: "sha256",
    notBeforeDate: new Date(Date.now() - 86_400_000),
    notAfterDate: new Date(Date.now() + 3650 * 86_400_000),
    extensions: [
      { name: "basicConstraints", cA: false },
      { name: "keyUsage", digitalSignature: true },
      { name: "extKeyUsage", serverAuth: true },
    ],
  });
  const identity = {
    cert: pair.cert,
    key: pair.private,
    token: randomBytes(16).toString("base64url"),
  };
  await writeFile(file, JSON.stringify(identity), { flag: "wx", mode: 0o600 });
  return identity;
}

export function pairingCode(identity: Identity): string {
  const der = new X509Certificate(identity.cert).raw;
  const pin = createHash("sha256").update(der).digest().subarray(0, 16).toString("base64url");
  return `${pin}.${identity.token}`;
}
