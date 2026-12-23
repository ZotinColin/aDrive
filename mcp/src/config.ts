import { readFile, rename, writeFile } from "node:fs/promises";
import { isIP } from "node:net";
import { hostname, networkInterfaces } from "node:os";
import { join } from "node:path";
import type { Endpoint } from "./bridge.js";

export const version = "0.2.0";
export interface Config extends Endpoint {
  name: string;
  advertise: string;
}

function lanAddress(): string {
  const ips = Object.entries(networkInterfaces()).flatMap(([name, list]) =>
    /^(docker|veth|br-|virbr)/.test(name) ? [] :
      (list ?? []).filter(i => !i.internal && i.family === "IPv4").map(i => i.address));
  return ips.find(ip => /^(192\.168\.|10\.|172\.(1[6-9]|2\d|3[01])\.)/.test(ip)) ?? "127.0.0.1";
}

function address(value: string): string {
  const host = value.trim().replace(/^\[(.+)\]$/, "$1");
  if (!isIP(host) && !/^[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}$/.test(host)) {
    throw new Error("请指定 IP 或主机名，不含协议和端口。");
  }
  return host;
}

export type Options = { listen?: string; connect?: string; port?: string; advertise?: string; name?: string };
export function explicit(options: Options) {
  return [options.listen, options.connect, options.port, options.advertise, options.name].some(v => v !== undefined);
}

export async function configuration(dir: string, options: Options): Promise<Config> {
  let saved: Config | undefined;
  const path = join(dir, "endpoint.json");
  try {
    saved = JSON.parse(await readFile(path, "utf8"));
    if (!saved || !["connect", "listen"].includes(saved.mode) || typeof saved.host !== "string") throw new Error();
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code !== "ENOENT") throw new Error("无法读取 Bridge 配置：" + path);
  }
  if (options.connect !== undefined && options.listen !== undefined) throw new Error("--listen 和 --connect 只能选择一项。");
  const mode = options.connect !== undefined ? "connect" : options.listen !== undefined ? "listen" : saved?.mode ?? "listen";
  const host = address(options.connect ?? options.listen ?? saved?.host ?? lanAddress());
  const port = Number(options.port ?? saved?.port ?? 7878);
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error("端口范围为 1–65535。");
  const name = (options.name ?? saved?.name ?? hostname()).trim().slice(0, 36);
  if (/[\u0000-\u001f\u007f]/.test(name)) throw new Error("名称含无效字符。");
  const previous = saved && host === saved.host && mode === saved.mode ? saved.advertise : undefined;
  const wildcard = host === "0.0.0.0" || host === "::";
  const advertise = mode === "connect" ? "" : address(options.advertise ?? previous ?? (wildcard ? lanAddress() : host));
  if (advertise === "::" || advertise === "0.0.0.0") throw new Error("请用 --advertise 指定手机可达的地址。");
  return { mode, host, port, advertise, name };
}

export async function saveConfig(dir: string, config: Config) {
  const path = join(dir, "endpoint.json");
  await writeFile(path + ".new", JSON.stringify(config) + "\n", { mode: 0o600 });
  await rename(path + ".new", path);
}
