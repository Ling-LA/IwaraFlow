// Original night coast illustration for the empty library and connection screen.
export function coast() {
  let seed = 87
  const rand = () => (seed = (seed * 16807) % 2147483647) / 2147483647
  const seq = (n, draw) => Array.from({ length: n }, (_, i) => draw(i)).join('')
  const rock = (base, amp, color, offset) =>
    `<path fill="${color}" d="M0 615 ${seq(251, (i) => {
      const x = i * 6,
        y =
          base +
          amp *
            (0.57 * Math.sin(i * 0.042 + offset) +
              0.18 * Math.cos(i * 0.134) +
              0.23 * Math.cos(i * 0.224) +
              rand() * 0.1)
      return `L${x} ${y | 0}`
    })} V650 H0Z"/>`
  const pine = (x, y, h) =>
    `<path fill="#081729" d="M${x} ${y - h} l-${h * 0.1} ${h * 0.4}h${h * 0.05}l-${h * 0.12} ${h * 0.31}h${h * 0.082}l-${h * 0.125} ${h * 0.29}h${h * 0.42}l-${h * 0.12} -${h * 0.29}h${h * 0.082}l-${h * 0.12} -${h * 0.31}h${h * 0.05}Z"/>`
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1500 620">
  <defs>
  <linearGradient id="sky" x2="0" y2="1"><stop stop-color="#091638"/><stop offset=".42" stop-color="#13538a"/><stop offset=".68" stop-color="#49c5ce"/><stop offset=".86" stop-color="#f2bd84"/></linearGradient>
  <radialGradient id="halo"><stop stop-color="#ffecab" stop-opacity=".72"/><stop offset="1" stop-color="#78faff" stop-opacity="0"/></radialGradient>
  <linearGradient id="ocean" x2=".2" y2="1"><stop stop-color="#2193a7"/><stop offset=".4" stop-color="#165585"/><stop offset="1" stop-color="#091d3b"/></linearGradient>
  <linearGradient id="beam" x2="1" y2=".5"><stop stop-color="#f9da90" stop-opacity="0"/><stop offset="1" stop-color="#ffdd95" stop-opacity=".5"/></linearGradient>
  </defs><rect width="1500" height="620" fill="url(#sky)"/>
  ${seq(255, () => `<circle fill="#fff" cx="${(rand() * 1500) | 0}" cy="${(rand() * 310) | 0}" r="${(rand() * 1.35).toFixed(1)}" opacity="${rand().toFixed(1)}"/>`)}
  <circle fill="url(#halo)" cx="1010" cy="250" r="290"/>
  <circle fill="#fff4c3" cx="1010" cy="250" r="83"/>
  ${seq(32, () => `<path fill="#bffff5" opacity=".16" d="M${(rand() * 1500) | 0} ${(180 + rand() * 210) | 0}q41 -9 85 -4q55 -19 129 -2l79 6Z"/>`)}
  <path fill="none" stroke="#d2fcff" stroke-linecap="round" d="M824 85l-133 63m140 -54l-44 21M1302 67l-91 42"/>
  ${rock(376, 86, '#3988a6', 0.3)}
  ${rock(412, 71, '#21567d', 1.2)}
  <path fill="#123862" d="M0 225Q188 235 320 401L597 455L781 470H0Z"/>
  <rect width="1500" height="175" y="445" fill="url(#ocean)"/>
  ${seq(360, () => {
    const y = 445 + rand() * 175,
      x = rand() * 1500
    return `<rect x="${x | 0}" y="${y | 0}" height="${(1 + rand() * 3) | 0}" width="${(rand() * 90) | 0}" rx="2" fill="${Math.abs(x - 996) < (y - 435) * 0.55 ? '#ffe9a4' : '#92e8fc'}" opacity="${(0.06 + rand() * 0.34).toFixed(2)}"/>`
  })}
  ${seq(60, () => `<rect x="${(975 + rand() * 55) | 0}" y="${(448 + rand() * 95) | 0}" height="2" width="${(rand() * 52) | 0}" fill="#ffeca2" opacity=".62"/>`)}
  <path fill="#092849" d="M1112 463l52 -36 20 1 22 -17 38 -13 69 5 38 -40 38 -5 51 -53 60 -3v178Z"/>
  <path fill="url(#beam)" d="M1265 253L532 38v180l733 45Z"/>
  <path fill="#e1c194" d="M1232 407l15 -120h33l15 119Z"/>
  <path fill="#526681" d="M1266 407l-1 -120h15l15 119Z"/>
  <path fill="#923d40" d="M1242 330l4 -30h36l3 30Z"/>
  <path fill="#061d36" d="M1236 275h56v14h-56zm2 -35 25 -20v-15h2v15l25 20h-6v36h-41v-36Z"/>
  <rect x="1249" y="242" width="28" height="30" fill="#ffdc85"/>
  <circle cx="1262" cy="257" r="50" fill="url(#halo)"/>
  <path fill="#0c2845" d="M1202 395l11 -16h31l17 16v23h-59z"/>
  <path fill="#ffd18b" d="M1211 397h8v9h-8zm16 0h8v9h-8z"/>
  <path fill="#081729" d="M813 622l194 -65 99 -13 98 -48 32 -6 74 -62 94 -11 96 -57v262Z"/>
  ${seq(54, () => {
    let x = 1100 + rand() * 410
    return pine(x, 550 - (x - 1100) * 0.4, rand() * (x - 980) * 0.33 + 13)
  })}
  <path fill="#0a2742" d="M790 498h87l-11 10h-61zM831 493v-89l-41 89zm5 0v-71l31 71z"/>
  <path fill="none" stroke="#0b3255" stroke-width="3" d="M857 249q12 -1 19 8q2 -11 17 -14m-59 -22q8 0 13 5q2 -7 11 -9m222 100q9 0 15 6q4 -8 14 -9"/>
  </svg>`
}
