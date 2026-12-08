// 5s motion-director cut, built on the Remotion fallback (src/md.tsx + src/beats.json).
// Beat grid: ~/motion-director/projects/her-ask/beatgrid.md
import React from "react";
import { AbsoluteFill, Easing, Img, interpolate, staticFile, useCurrentFrame, useVideoConfig } from "remotion";
import { Audio } from "@remotion/media";
import { loadFont } from "@remotion/fonts";
import { Line, t, useSafe } from "./md";

loadFont({ family: "Inter", url: staticFile("fonts/Inter.woff2"), weight: "100 900" });
loadFont({ family: "Instrument Serif", url: staticFile("fonts/InstrumentSerif-Italic.woff2"), style: "italic" });

const ACCENT = "#7C9CFF";
const HOT = "#FF5E8A";
const clamp = { extrapolateLeft: "clamp", extrapolateRight: "clamp" } as const;
const OUT = Easing.bezier(0.16, 1, 0.3, 1); // arrive slow
const IO = Easing.bezier(0.65, 0, 0.35, 1); // camera both ways

// The real screenshot (face and name destroyed): 1080x2400.
const IMG_W = 1080;
const IMG_H = 2400;
// Her last message, measured from the pixels: x 147-746, y 2081-2185.
const BUB = { x: 147, y: 2081, w: 600, h: 104 };

/** Silk ground in the film's two colours, with a soft depth-of-field haze. */
const Silk: React.FC = () => {
  const s = useCurrentFrame() / 30;
  return (
    <AbsoluteFill style={{ background: "#07070D", overflow: "hidden" }}>
      <AbsoluteFill
        style={{
          background: `radial-gradient(1100px 1100px at ${30 + s * 6}% ${20 + s * 3}%, rgba(92,110,255,0.55), transparent 62%),
            radial-gradient(1000px 1000px at ${80 - s * 5}% ${78 - s * 4}%, rgba(255,70,130,0.45), transparent 62%),
            radial-gradient(700px 700px at 50% 50%, rgba(255,255,255,0.05), transparent 70%)`,
          filter: "blur(30px)",
        }}
      />
    </AbsoluteFill>
  );
};

/** Phone fixed in the frame; the chat scrolls inside it, then the camera pushes to her line. */
const X0 = 190; // screen origin in the frame
const Y0 = 500;
const K = 0.648; // image px -> frame px
const VH = 1330; // visible screen height in frame px
const MAX_SCROLL = IMG_H - VH / K; // image px
// her bubble centre in the frame once scrolled to the bottom
const BX = X0 + (BUB.x + BUB.w / 2) * K;
const BY = Y0 + (BUB.y + BUB.h / 2 - MAX_SCROLL) * K;
const ZT = 2.3; // push zoom
const TX = 540 - BX * ZT;
const TY = 900 - BY * ZT;

const World: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const s = frame / fps;
  const drop = t("drop");
  const logo = t("logo");

  const glide = interpolate(s, [0.1, drop - 0.05], [0, 1], { ...clamp, easing: IO });
  const push = interpolate(s, [drop, drop + 0.6], [0, 1], { ...clamp, easing: OUT });
  const drift = interpolate(s, [drop + 0.6, 5], [0, 1], clamp); // the group drifts as one body
  const end = interpolate(s, [logo, logo + 0.35], [0, 1], { ...clamp, easing: OUT });

  const scroll = MAX_SCROLL * glide;
  const z = 1 + (ZT - 1) * push + 0.04 * drift;
  const tx = TX * push - BX * 0.04 * drift;
  const ty = TY * push - BY * 0.04 * drift;
  const rx = interpolate(glide, [0, 1], [14, 4]) * (1 - push);
  const ry = interpolate(glide, [0, 1], [-10, -3]) * (1 - push);

  const ring = interpolate(s, [drop + 0.15, drop + 0.55], [0, 1], { ...clamp, easing: OUT });
  const perim = 2 * (BUB.w + 24 + BUB.h + 24);
  const sweep = interpolate(s, [drop + 0.2, drop + 0.75], [-0.4, 1.4], clamp);
  const spot = interpolate(s, [drop + 0.3, drop + 0.6], [0, 1], { ...clamp, easing: OUT });

  return (
    <AbsoluteFill style={{ filter: end ? `blur(${end * 24}px)` : undefined }}>
      <AbsoluteFill style={{ perspective: 2400 }}>
        <div style={{ position: "absolute", left: 0, top: 0, width: 1080, height: 1920, transformOrigin: "0 0", transform: `translate(${tx}px, ${ty}px) scale(${z})` }}>
          <div
            style={{
              position: "absolute",
              left: X0,
              top: Y0,
              width: IMG_W * K,
              height: VH,
              transform: `rotateX(${rx}deg) rotateY(${ry}deg)`,
              transformOrigin: "50% 30%",
            }}
          >
            <div style={{ position: "absolute", inset: -70, borderRadius: 140, background: `linear-gradient(135deg, ${ACCENT}, ${HOT})`, filter: "blur(70px)", opacity: 0.5 }} />
            <div style={{ position: "absolute", inset: -16, borderRadius: 78, background: "#0d0d12", boxShadow: "0 50px 140px rgba(0,0,0,0.6), inset 0 0 0 2px rgba(255,255,255,0.14)" }} />
            <div style={{ position: "absolute", inset: 0, borderRadius: 64, overflow: "hidden", background: "white" }}>
              <div style={{ position: "absolute", left: 0, top: 0, width: IMG_W, height: IMG_H, transformOrigin: "0 0", transform: `scale(${K}) translateY(${-scroll}px)` }}>
                <Img src={staticFile("md/chat-safe.png")} style={{ width: IMG_W, height: IMG_H, display: "block" }} />
                <div
                  style={{
                    position: "absolute", left: BUB.x, top: BUB.y, width: BUB.w, height: BUB.h, borderRadius: 52, mixBlendMode: "screen",
                    background: `linear-gradient(105deg, transparent ${(sweep - 0.2) * 100}%, rgba(255,255,255,0.8) ${sweep * 100}%, transparent ${(sweep + 0.2) * 100}%)`,
                  }}
                />
                <svg style={{ position: "absolute", left: 0, top: 0, overflow: "visible" }} width={IMG_W} height={IMG_H}>
                  <rect x={BUB.x - 12} y={BUB.y - 12} width={BUB.w + 24} height={BUB.h + 24} rx={64} fill="none" stroke={HOT} strokeWidth={8}
                    strokeDasharray={perim} strokeDashoffset={perim * (1 - ring)} style={{ filter: `drop-shadow(0 0 ${18 * ring}px ${HOT})` }} />
                </svg>
              </div>
            </div>
          </div>
        </div>
      </AbsoluteFill>
      {/* spotlight: everything but her line falls back once the push lands */}
      <AbsoluteFill
        style={{
          opacity: spot,
          background: `linear-gradient(180deg, rgba(7,7,13,0.78) 0px, rgba(7,7,13,0.62) 700px, transparent 780px, transparent 1020px, rgba(7,7,13,0.9) 1100px, rgba(7,7,13,0.96) 1920px)`,
        }}
      />
      <AbsoluteFill style={{ background: "#07070D", opacity: end * 0.7 }} />
    </AbsoluteFill>
  );
};

export const HerAsk: React.FC = () => {
  const safe = useSafe();
  return (
    <AbsoluteFill>
      <Silk />
      <World />

      {/* s1 hook: over the product, top of the safe box */}
      <div style={{ position: "absolute", left: safe.l, right: 1080 - safe.r, top: safe.t + 20, textAlign: "left" }}>
        <Line
          enter="words@B0"
          exit="blur@B3+0.2"
          style={{ fontFamily: "Inter", fontWeight: 800, fontSize: 92, lineHeight: 1.04, letterSpacing: "-0.02em", color: "white", textShadow: "0 6px 40px rgba(0,0,0,0.6)" }}
        >
          Watch her ask me out.
        </Line>
      </div>

      {/* s2 stamp, under her line, above the caption band */}
      <div style={{ position: "absolute", left: safe.l, top: 1120 }}>
        <Line
          enter="scale@B5"
          exit="blur@B8-0.1"
          style={{
            fontFamily: "Instrument Serif",
            fontStyle: "italic",
            fontSize: 176,
            lineHeight: 1,
            color: HOT,
            textShadow: `0 0 60px rgba(255,94,138,0.55), 0 8px 30px rgba(0,0,0,0.5)`,
          }}
        >
          She asked.
        </Line>
      </div>

      {/* s3 end card over the blurred chat */}
      <div style={{ position: "absolute", left: safe.l, right: 1080 - safe.r, top: 640 }}>
        <Line enter="words@B8" exit="end@B10" style={{ fontFamily: "Inter", fontWeight: 800, fontSize: 132, lineHeight: 1.02, letterSpacing: "-0.02em", color: "white" }}>
          F*ck Date
        </Line>
        <Line
          enter="words@B8+0.12"
          exit="end@B10"
          style={{ fontFamily: "Instrument Serif", fontStyle: "italic", fontSize: 168, lineHeight: 1.05, color: HOT, textShadow: `0 0 60px rgba(255,94,138,0.45)` }}
        >
          Accelerator
        </Line>
      </div>

      <Audio name="Score" src={staticFile("md/score-5s.wav")} />
    </AbsoluteFill>
  );
};
