import fs from "fs";

const INPUT_FILE = process.argv[2] || "worker.js";
const OUTPUT_FILE = process.argv[3] || "worker.obf.js";

const ENIGMA_SEED = 42;
const ROTOR_STEP = 7;
const ALPHABET_SIZE = 95;
const ASCII_OFFSET = 32;

function enigmaEncrypt(text, seed = ENIGMA_SEED, step = ROTOR_STEP) {
  let out = "";
  let rotor = seed;
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i);
    if (code >= ASCII_OFFSET && code <= 126) {
      const shifted = ((code - ASCII_OFFSET + rotor) % ALPHABET_SIZE) + ASCII_OFFSET;
      out += String.fromCharCode(shifted);
    } else {
      out += text[i];
    }
    rotor = (rotor + step + i) % ALPHABET_SIZE;
  }
  return out;
}

const ENIGMA_DECODER = `
function _d(s){
  let o="",r=42,a=95,b=32,t=7;
  for(let i=0;i<s.length;i++){
    const c=s.charCodeAt(i);
    o+=(c>=b&&c<=126)?String.fromCharCode(((c-b-(r%a)+a)%a)+b):s[i];
    r=(r+t+i)%a;
  }
  return o;
}
`.trim();

// Define encrypted keyword constants
const keywords = {
  VLESS: enigmaEncrypt("vless"),
  VLESS_UPPER: enigmaEncrypt("VLESS"),
  PROXY: enigmaEncrypt("proxy"),
  WEBSOCKET: enigmaEncrypt("WebSocket"),
  TROJAN: enigmaEncrypt("trojan"),
  SHADOWSOCKS: enigmaEncrypt("shadowsocks"),
};

const keywordConstants = Object.entries(keywords)
  .map(([name, encrypted]) => {
    const escaped = encrypted.replace(/\\/g, "\\\\").replace(/"/g, '\\"');
    return `const K_${name} = _d("${escaped}");`;
  })
  .join("\n");

let code = fs.readFileSync(INPUT_FILE, "utf8");

// Replace literal sensitive keywords with constants
code = code.replace(/"vless"/g, 'K_VLESS');
code = code.replace(/"VLESS"/g, 'K_VLESS_UPPER');
code = code.replace(/`vless:\/\//g, '`${K_VLESS}://');
code = code.replace(/"proxy"/g, 'K_PROXY');
code = code.replace(/"WebSocket"/g, 'K_WEBSOCKET');
code = code.replace(/"trojan"/g, 'K_TROJAN');
code = code.replace(/"shadowsocks"/g, 'K_SHADOWSOCKS');

// Inject decoder and constants after imports
const importMatch = code.match(/^((?:import\s+.*?;\s*\n)*)/);
const importBlock = importMatch ? importMatch[0] : "";
const restCode = code.slice(importBlock.length);

code = importBlock + "\n" + ENIGMA_DECODER + "\n\n" + keywordConstants + "\n\n" + restCode;

fs.writeFileSync(OUTPUT_FILE, code, "utf8");

console.log(`Obfuscated Worker: ${OUTPUT_FILE}`);
console.log(`Keywords encrypted: ${Object.keys(keywords).length}`);
