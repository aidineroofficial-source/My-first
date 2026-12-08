// 10s motion-director cut in the "studio" theme, on the Remotion fallback.
// Plan: ~/motion-director/projects/her-ask-10/beatgrid.md (times below are the grid's, in seconds).
// Sound: effects only (the synth's sfx stem), no music.
import React from "react";
import { AbsoluteFill, Easing, Img, interpolate, staticFile, useCurrentFrame, useVideoConfig } from "remotion";
import { Audio } from "@remotion/media";
import { loadFont } from "@remotion/fonts";

loadFont({ family: "Inter", url: staticFile("fonts/Inter.woff2"), weight: "100 900" });
loadFont({ family: "Instrument Serif", url: staticFile("fonts/InstrumentSerif-Italic.woff2"), style: "italic" });

// Studio ground from one accent: hi = accent + 62% white, deep = accent 22% on near-black.
const HI = "#FFB9CC";
const MID = "#FF5E8A";
const DEEP = "#3A1520";
const INTER = "Inter";
const SERIF = "Instrument Serif";

const C = { extrapolateLeft: "clamp", extrapolateRight: "clamp" } as const;
const EXPO = Easing.bezier(0.16, 1, 0.3, 1);
const BACK = Easing.out(Easing.back(2));
const BACK_SOFT = Easing.out(Easing.back(1.5));
const BACK_IN = Easing.in(Easing.back(1.6));
const IO = Easing.inOut(Easing.cubic);

const useS = () => {
  const f = useCurrentFrame();
  const { fps } = useVideoConfig();
  return f / fps;
};
/** 0..1 (overshooting with back eases) between a and a+d. */
const p = (s: number, a: number, d: number, easing = EXPO) => interpolate(s, [a, a + d], [0, 1], { ...C, easing });

// ---------------- the world ----------------
const flower = (R: number, petals: number, depth: number, seed: number) => {
  const pts: string[] = [];
  for (let i = 0; i <= 120; i++) {
    const a = (i / 120) * Math.PI * 2;
    const r = R * (1 - depth * 0.5 * (1 + Math.cos(petals * a + seed)));
    pts.push(`${(R + r * Math.cos(a)).toFixed(1)},${(R + r * Math.sin(a)).toFixed(1)}`);
  }
  return `M${pts.join(" L")} Z`;
};

const Ground: React.FC = () => {
  const s = useS();
  const b1 = p(s, 0, 1.1);
  const b2 = p(s, 0.15, 1.1);
  return (
    <AbsoluteFill style={{ overflow: "hidden", background: `radial-gradient(85% 70% at 50% 42%, ${HI} 0%, ${MID} 32%, ${DEEP} 82%)` }}>
      {/* sunburst, 10deg/s */}
      <div
        style={{
          position: "absolute",
          left: 540 - 1500,
          top: 845 - 1500,
          width: 3000,
          height: 3000,
          borderRadius: 3000,
          rotate: `${s * 10}deg`,
          background: "repeating-conic-gradient(rgba(255,255,255,0.075) 0deg 7.5deg, transparent 7.5deg 15deg)",
          maskImage: "radial-gradient(circle, black 0%, transparent 62%)",
        }}
      />
      <svg width={1100} height={1100} style={{ position: "absolute", left: -520, top: -470, opacity: 0.9 * b1, scale: `${0.3 + 0.7 * b1}`, rotate: `${-40 + 40 * b1 + s * 3.5}deg` }}>
        <path d={flower(550, 5, 0.38, 4)} fill={DEEP} />
      </svg>
      <svg width={860} height={860} style={{ position: "absolute", left: 620, top: 1360, opacity: 0.85 * b2, scale: `${0.3 + 0.7 * b2}`, rotate: `${40 - 40 * b2 - s * 3}deg` }}>
        <path d={flower(430, 6, 0.38, 9)} fill="rgba(255,255,255,0.9)" />
      </svg>
    </AbsoluteFill>
  );
};

const TITLE: React.CSSProperties = {
  fontFamily: INTER,
  fontWeight: 800,
  fontSize: 150,
  lineHeight: 0.98,
  letterSpacing: "-0.02em",
  color: "white",
  textShadow: `0 10px 40px rgba(58,21,32,0.6)`,
  whiteSpace: "nowrap",
};

/** A word that pops: scale 0.2 to 1, y 50 to 0, 0.42s back.out. */
const PopWord: React.FC<{ at: number; children: React.ReactNode; style?: React.CSSProperties }> = ({ at, children, style }) => {
  const s = useS();
  const k = p(s, at, 0.42, BACK);
  const o = p(s, at, 0.12);
  return <span style={{ display: "inline-block", scale: `${0.2 + 0.8 * k}`, translate: `0px ${50 * (1 - k)}px`, opacity: o, ...style }}>{children}</span>;
};

// ---------------- s1 claim, 0 to 2.0 ----------------
const Claim: React.FC = () => {
  const s = useS();
  const out = p(s, 1.75, 0.25, Easing.in(Easing.cubic));
  const draw = p(s, 0.05, 0.7, IO);
  const undraw = p(s, 1.35, 0.35, IO);
  const cur = p(s, 0.6, 0.45, IO);
  const sel = p(s, 1.1, 0.32, Easing.out(Easing.cubic));
  const inv = p(s, 1.12, 0.12);
  const tools = 1 - p(s, 1.72, 0.15);
  if (s > 2.05) return null;
  return (
    <AbsoluteFill>
      <svg width={1080} height={1920} style={{ position: "absolute", inset: 0 }}>
        <path
          d="M-60 1060 C 220 940, 480 1150, 720 1010 S 1010 900, 1160 960"
          pathLength={1}
          fill="none"
          stroke="rgba(255,255,255,0.92)"
          strokeWidth={16}
          strokeLinecap="round"
          strokeDasharray="1 1"
          strokeDashoffset={1 - draw + -undraw}
        />
      </svg>
      <div style={{ position: "absolute", left: 0, right: 0, top: 560, textAlign: "center", scale: `${1 + 0.7 * out}`, opacity: 1 - out, filter: out ? `blur(${14 * out}px)` : undefined }}>
        <div style={TITLE}>
          <PopWord at={0.15}>From</PopWord> <PopWord at={0.21}>hey</PopWord>
        </div>
        <div style={TITLE}>
          <PopWord at={0.27}>to</PopWord>{" "}
          <PopWord at={0.33}>
            <span style={{ position: "relative", display: "inline-block", padding: "0 14px", borderRadius: 10, background: `rgba(255,255,255,${inv})`, color: inv > 0.5 ? DEEP : "white", textShadow: inv > 0.5 ? "none" : undefined }}>
              hang.
              {/* selection box, dragged from its top-left */}
              <span
                style={{
                  position: "absolute",
                  left: -18,
                  top: -14,
                  width: `calc(${sel * 100}% + 36px)`,
                  height: `calc(${sel * 100}% + 28px)`,
                  border: "3px dashed rgba(255,255,255,0.95)",
                  opacity: sel > 0 ? tools : 0,
                  boxSizing: "border-box",
                }}
              >
                {sel > 0.98 &&
                  [
                    { left: -10, top: -10 },
                    { right: -10, top: -10 },
                    { left: -10, bottom: -10 },
                    { right: -10, bottom: -10 },
                  ].map((pos, i) => <span key={i} style={{ position: "absolute", width: 16, height: 16, background: "white", border: `3px solid ${DEEP}`, ...pos }} />)}
              </span>
              {/* cursor, glides to the word's bottom-right corner */}
              <svg
                width={64}
                height={64}
                viewBox="0 0 24 24"
                style={{
                  position: "absolute",
                  left: `calc(100% + ${6 + 420 * (1 - cur)}px)`,
                  top: `calc(100% + ${-6 + 520 * (1 - cur)}px)`,
                  opacity: s >= 0.6 ? tools : 0,
                  filter: "drop-shadow(0 6px 10px rgba(0,0,0,0.35))",
                }}
              >
                <path d="M4 2 L4 20 L9 15 L12.5 22 L15.5 20.6 L12 14 L19 14 Z" fill="white" stroke="#111" strokeWidth={1.2} strokeLinejoin="round" />
              </svg>
            </span>
          </PopWord>
        </div>
      </div>
    </AbsoluteFill>
  );
};

// ---------------- s2 proof, 2.0 to 6.0 ----------------
const IMG_W = 1080;
const IMG_H = 2400;
const PH_W = 600; // screen width in frame px
const PH_H = 1100;
const K = PH_W / IMG_W;
const MAX_SCROLL = IMG_H - PH_H / K;

const CARDS = [
  { src: "md/card-future.png", w: 800, h: 148, at: 2.75, scale: 0.92 },
  { src: "md/card-explicit.png", w: 800, h: 148, at: 3.5, scale: 0.92 },
  { src: "md/card-hang.png", w: 597, h: 100, at: 4.25, scale: 1.3 },
];

const Proof: React.FC = () => {
  const s = useS();
  if (s < 1.95 || s > 6.05) return null;
  const pop = p(s, 2.0, 0.55, BACK);
  const gone = p(s, 5.75, 0.25, BACK_IN);
  const turn = interpolate(s, [2.0, 5.75], [-14, 10], { ...C, easing: Easing.inOut(Easing.quad) });
  const scroll = MAX_SCROLL * p(s, 2.3, 2.7, IO);
  const back = p(s, 2.75, 0.4) + p(s, 4.25, 0.4); // phone falls back further as each card arrives
  const ring = p(s, 4.6, 0.4, IO);
  const sweep = interpolate(s, [4.6, 5.2], [-0.4, 1.4], C);
  const perim = 2 * (597 + 24 + 100 + 24);

  return (
    <AbsoluteFill style={{ perspective: 1800, scale: `${1 - gone}` }}>
      {/* the phone, real screenshot inside */}
      <div
        style={{
          position: "absolute",
          left: 540 - PH_W / 2,
          top: 330,
          width: PH_W,
          height: PH_H,
          scale: `${0.4 + 0.6 * pop}`,
          rotate: `${-10 * (1 - pop)}deg`,
          translate: `0px ${120 * (1 - pop)}px`,
          opacity: p(s, 2.0, 0.12),
          transform: `rotateY(${turn}deg)`,
          filter: back ? `blur(${5 * back}px) brightness(${1 - 0.2 * back})` : undefined,
        }}
      >
        <div style={{ position: "absolute", inset: -18, borderRadius: 78, background: "rgba(255,255,255,0.22)", backdropFilter: "blur(14px)", boxShadow: "inset 0 1.5px 0 rgba(255,255,255,0.75), inset 0 0 0 1.5px rgba(255,255,255,0.3), 0 40px 80px -30px rgba(0,0,0,0.55), 0 0 60px -10px " + HI }} />
        <div style={{ position: "absolute", inset: 0, borderRadius: 62, overflow: "hidden", background: "white" }}>
          <Img src={staticFile("md/chat-safe.png")} style={{ position: "absolute", left: 0, top: 0, width: IMG_W, height: IMG_H, transformOrigin: "0 0", transform: `scale(${K}) translateY(${-scroll}px)` }} />
        </div>
      </div>

      {/* the real bubbles, lifted out as cards and stacked */}
      {CARDS.map((c, i) => {
        if (s < c.at) return null;
        const k = p(s, c.at, 0.5, BACK_SOFT);
        const level = CARDS.slice(i + 1).reduce((acc, n) => acc + p(s, n.at, 0.45), 0);
        const w = Math.round(c.w * c.scale);
        const h = Math.round(c.h * c.scale);
        const cy = 1120 - level * 200;
        const isHer = i === CARDS.length - 1;
        return (
          <div
            key={c.src}
            style={{
              position: "absolute",
              left: Math.round(540 - w / 2),
              top: Math.round(cy - h / 2),
              width: w,
              height: h,
              scale: `${(0.6 + 0.4 * k) * (1 - 0.06 * level)}`,
              translate: `0px ${80 * (1 - k)}px`,
              opacity: p(s, c.at, 0.15) * Math.max(0, 1 - 0.42 * level),
              filter: `drop-shadow(0 24px 30px rgba(58,21,32,0.45))${level > 0.01 ? ` blur(${(2.5 * level).toFixed(2)}px)` : ""}`,
            }}
          >
            <Img src={staticFile(c.src)} style={{ width: w, height: h, display: "block" }} />
            {isHer && (
              <>
                <div style={{ position: "absolute", inset: 0, borderRadius: h / 2, overflow: "hidden", mixBlendMode: "screen" }}>
                  <div style={{ position: "absolute", inset: 0, background: `linear-gradient(105deg, transparent ${(sweep - 0.16) * 100}%, rgba(255,255,255,0.85) ${sweep * 100}%, transparent ${(sweep + 0.16) * 100}%)` }} />
                </div>
                <svg width={w + 30} height={h + 30} style={{ position: "absolute", left: -15, top: -15, overflow: "visible" }}>
                  <rect
                    x={2}
                    y={2}
                    width={w + 26}
                    height={h + 26}
                    rx={(h + 26) / 2}
                    fill="none"
                    stroke="white"
                    strokeWidth={6}
                    pathLength={perim}
                    strokeDasharray={perim}
                    strokeDashoffset={perim * (1 - ring)}
                  />
                </svg>
              </>
            )}
          </div>
        );
      })}
    </AbsoluteFill>
  );
};

// ---------------- s3 count, 6.0 to 8.0 ----------------
const Count: React.FC = () => {
  const s = useS();
  if (s < 5.95 || s > 8.05) return null;
  const n = Math.max(1, Math.round(interpolate(s, [6.0, 6.8], [1, 15], { ...C, easing: Easing.out(Easing.cubic) })));
  const show = p(s, 6.0, 0.15);
  const stamp = interpolate(s, [6.8, 6.95], [1.06, 1], { ...C, easing: EXPO });
  const label = p(s, 6.1, 0.4, BACK);
  const out = p(s, 7.75, 0.25, Easing.in(Easing.cubic));
  return (
    <AbsoluteFill style={{ scale: `${1 + 0.7 * out}`, opacity: 1 - out, filter: out ? `blur(${14 * out}px)` : undefined }}>
      <div style={{ position: "absolute", left: 0, right: 0, top: 380, textAlign: "center" }}>
        <div style={{ ...TITLE, fontSize: 440, lineHeight: 1, opacity: show, scale: `${s < 6.8 ? 0.85 + 0.15 * p(s, 6.0, 0.5, BACK) : stamp}`, fontVariantNumeric: "tabular-nums" }}>{n}</div>
        <div style={{ ...TITLE, fontSize: 84, marginTop: 6, opacity: label, scale: `${0.6 + 0.4 * label}` }}>messages.</div>
        <div style={{ marginTop: 70 }}>
          <PopWord at={7.0} style={{ fontFamily: SERIF, fontStyle: "italic", fontSize: 190, lineHeight: 1, color: "white", textShadow: `0 10px 40px rgba(58,21,32,0.6)` }}>
            She asked.
          </PopWord>
        </div>
      </div>
    </AbsoluteFill>
  );
};

// ---------------- s4 end card, 8.0 to 10.0 ----------------
const End: React.FC = () => {
  const s = useS();
  if (s < 7.95) return null;
  const pill = p(s, 8.6, 0.45, BACK);
  return (
    <AbsoluteFill>
      <div style={{ position: "absolute", left: 0, right: 0, top: 600, textAlign: "center" }}>
        <div style={TITLE}>
          <PopWord at={8.0}>F*ck</PopWord> <PopWord at={8.06}>Date</PopWord>
        </div>
        <div>
          <PopWord at={8.14} style={{ fontFamily: SERIF, fontStyle: "italic", fontSize: 200, lineHeight: 1.05, color: "white", textShadow: `0 10px 40px rgba(58,21,32,0.6)` }}>
            Accelerator
          </PopWord>
        </div>
        <div
          style={{
            display: "inline-block",
            marginTop: 70,
            padding: "26px 56px",
            borderRadius: 100,
            fontFamily: INTER,
            fontWeight: 700,
            fontSize: 58,
            color: DEEP,
            background: "white",
            backdropFilter: "blur(14px) saturate(170%)",
            boxShadow: "inset 0 1.5px 0 rgba(255,255,255,0.75), inset 0 0 0 1.5px rgba(255,255,255,0.3), 0 30px 60px -25px rgba(0,0,0,0.5)",
            scale: `${0.3 + 0.7 * pill}`,
            opacity: p(s, 8.6, 0.12),
          }}
        >
          Link in bio
        </div>
      </div>
    </AbsoluteFill>
  );
};

export const HerAsk10: React.FC = () => (
  <AbsoluteFill>
    <Ground />
    <Claim />
    <Proof />
    <Count />
    <End />
    <Audio name="Sound effects" src={staticFile("md/sfx-10s.wav")} />
  </AbsoluteFill>
);
