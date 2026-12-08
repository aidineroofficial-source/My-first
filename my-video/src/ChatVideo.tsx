import React from "react";
import {
  AbsoluteFill,
  Easing,
  Interactive,
  interpolate,
  Sequence,
  spring,
  staticFile,
  useCurrentFrame,
  useVideoConfig,
} from "remotion";
import { Audio } from "@remotion/media";
import { loadFont } from "@remotion/fonts";

const inter = "Inter";
const serif = "Instrument Serif";
loadFont({ family: inter, url: staticFile("fonts/Inter.woff2"), weight: "100 900" });
loadFont({ family: serif, url: staticFile("fonts/InstrumentSerif-Italic.woff2"), style: "italic" });

export type ChatMessage = {
  readonly from: "me" | "her";
  readonly text: string;
};

export type ChatVideoProps = {
  readonly title: string;
  readonly messages: ChatMessage[];
};

// ---- Timeline constants (frames @ 30fps) ----
export const INTRO = 75; // 2.5s title
const CHAT_START = INTRO;
const OUTRO_LEN = 135; // 4.5s result + CTA

const ACCENT = "#7C9CFF";
const HOT = "#FF5E8A";

// Each message: typing/compose delay + reading time based on length.
const timeline = (messages: ChatMessage[]) => {
  let t = CHAT_START + 12;
  return messages.map((m, i) => {
    const prev = messages[i - 1];
    const typing = m.from === "her" ? 16 : 6;
    const start = t + typing;
    const typingStart = m.from === "her" && prev?.from !== "her" ? t : null;
    t = start + Math.round(14 + m.text.length * 0.42);
    return { start, typingStart, end: t };
  });
};

export const chatDuration = (messages: ChatMessage[]) => {
  const tl = timeline(messages);
  return tl[tl.length - 1].end + 40 + OUTRO_LEN;
};

// ---- Layout estimation for bubbles (phone content width = 860) ----
const FONT = 33;
const LINE = 44;
const CHARS_PER_LINE = 27;
const bubbleHeight = (m: ChatMessage) =>
  Math.max(1, Math.ceil(m.text.length / CHARS_PER_LINE)) * LINE + 34;
const ROW_GAP = 14;
const VIEWPORT = 1200; // visible message area height inside phone

// Annotation chips keyed to message indices
const NOTES: { at: number; n: string; label: string }[] = [
  { at: 1, n: "01", label: "Match her energy" },
  { at: 5, n: "02", label: "Future-pace the feeling" },
  { at: 8, n: "03", label: "Raise the stakes" },
  { at: 11, n: "04", label: "Tease. Don't tell." },
  { at: 14, n: "05", label: "She asks YOU to hang" },
];

// ---------------- Background ----------------
const Background: React.FC = () => {
  const frame = useCurrentFrame();
  return (
    <AbsoluteFill style={{ backgroundColor: "#07070D", overflow: "hidden" }}>
      <AbsoluteFill
        style={{
          background: `radial-gradient(900px 900px at ${interpolate(frame, [0, 600], [20, 70])}% ${interpolate(frame, [0, 600], [15, 35])}%, rgba(92,110,255,0.35), transparent 60%),
            radial-gradient(800px 800px at ${interpolate(frame, [0, 600], [85, 30])}% ${interpolate(frame, [0, 600], [80, 65])}%, rgba(255,70,130,0.28), transparent 60%)`,
        }}
      />
      {/* fine grid */}
      <AbsoluteFill
        style={{
          backgroundImage:
            "linear-gradient(rgba(255,255,255,0.035) 1px, transparent 1px), linear-gradient(90deg, rgba(255,255,255,0.035) 1px, transparent 1px)",
          backgroundSize: "60px 60px",
          backgroundPosition: `0px ${-frame * 0.6}px`,
          maskImage: "radial-gradient(circle at 50% 45%, black, transparent 75%)",
        }}
      />
      {/* floating particles */}
      {new Array(26).fill(0).map((_, i) => {
        const x = (i * 397) % 1080;
        const speed = 0.4 + ((i * 7) % 10) / 10;
        const y = (((i * 613) % 1920) - frame * speed * 2 + 1920 * 4) % 1920;
        const size = 2 + (i % 4);
        return (
          <div
            key={i}
            style={{
              position: "absolute",
              left: x,
              top: y,
              width: size,
              height: size,
              borderRadius: size,
              background: i % 3 === 0 ? HOT : "white",
              opacity: 0.12 + (i % 5) * 0.06,
              boxShadow: `0 0 ${size * 4}px ${i % 3 === 0 ? HOT : ACCENT}`,
            }}
          />
        );
      })}
    </AbsoluteFill>
  );
};

// ---------------- Intro ----------------
const Intro: React.FC<{ title: string }> = ({ title }) => {
  const frame = useCurrentFrame();
  const { fps, durationInFrames } = useVideoConfig();
  const words = title.split(" ");
  return (
    <AbsoluteFill
      style={{
        justifyContent: "center",
        alignItems: "center",
        opacity: interpolate(frame, [durationInFrames - 10, durationInFrames], [1, 0], {
          extrapolateLeft: "clamp",
          extrapolateRight: "clamp",
        }),
        scale: interpolate(frame, [durationInFrames - 10, durationInFrames], [1, 1.15], {
          extrapolateLeft: "clamp",
          extrapolateRight: "clamp",
        }),
        filter: `blur(${interpolate(frame, [durationInFrames - 10, durationInFrames], [0, 14], { extrapolateLeft: "clamp", extrapolateRight: "clamp" })}px)`,
      }}
    >
      <Interactive.Div
        name="Eyebrow"
        style={{
          fontFamily: inter,
          fontWeight: 600,
          fontSize: 34,
          letterSpacing: 10,
          color: ACCENT,
          textTransform: "uppercase",
          marginBottom: 30,
          opacity: interpolate(frame, [4, 18], [0, 1], { extrapolateLeft: "clamp", extrapolateRight: "clamp" }),
          translate: interpolate(frame, [4, 22], ["0px 30px", "0px 0px"], {
            extrapolateLeft: "clamp",
            extrapolateRight: "clamp",
            easing: Easing.bezier(0.16, 1, 0.3, 1),
          }),
        }}
      >
        Text Game Breakdown
      </Interactive.Div>
      <div style={{ display: "flex", flexWrap: "wrap", justifyContent: "center", gap: "0 28px", width: 920 }}>
        {words.map((w, i) => {
          const s = spring({ frame: frame - 8 - i * 5, fps, config: { damping: 14, mass: 0.7 } });
          return (
            <span
              key={i}
              style={{
                fontFamily: i === words.length - 1 ? serif : inter,
                fontStyle: i === words.length - 1 ? "italic" : "normal",
                fontWeight: i === words.length - 1 ? 400 : 800,
                fontSize: i === words.length - 1 ? 150 : 128,
                lineHeight: 1.05,
                letterSpacing: i === words.length - 1 ? 0 : -4,
                color: "white",
                display: "inline-block",
                opacity: s,
                translate: `0px ${(1 - s) * 80}px`,
                filter: `blur(${(1 - s) * 10}px)`,
                background: i === words.length - 1 ? `linear-gradient(90deg, ${ACCENT}, ${HOT})` : undefined,
                WebkitBackgroundClip: i === words.length - 1 ? "text" : undefined,
                WebkitTextFillColor: i === words.length - 1 ? "transparent" : undefined,
              }}
            >
              {w}
            </span>
          );
        })}
      </div>
      <Interactive.Div
        name="Intro subtitle"
        style={{
          fontFamily: inter,
          fontWeight: 500,
          fontSize: 44,
          color: "rgba(255,255,255,0.7)",
          marginTop: 40,
          opacity: interpolate(frame, [30, 44], [0, 1], { extrapolateLeft: "clamp", extrapolateRight: "clamp" }),
        }}
      >
        Real conversation. Real result.
      </Interactive.Div>
    </AbsoluteFill>
  );
};

// ---------------- Chat pieces ----------------
const BlurredAvatar: React.FC<{ size: number }> = ({ size }) => (
  <div
    style={{
      width: size,
      height: size,
      borderRadius: size,
      flexShrink: 0,
      overflow: "hidden",
      position: "relative",
      background: "linear-gradient(135deg, #c98b6b, #6d5a8c 45%, #2c3e50 75%, #e3a4c4)",
    }}
  >
    <div
      style={{
        position: "absolute",
        inset: 0,
        backdropFilter: "blur(6px)",
        background:
          "radial-gradient(circle at 50% 38%, rgba(60,40,40,0.9) 0 18%, transparent 30%), radial-gradient(circle at 50% 95%, rgba(30,30,40,0.9) 0 35%, transparent 50%)",
        filter: "blur(5px)",
      }}
    />
  </div>
);

const TypingDots: React.FC = () => {
  const frame = useCurrentFrame();
  return (
    <div style={{ display: "flex", gap: 10, padding: "24px 30px", background: "#E9E9EB", borderRadius: 40 }}>
      {[0, 1, 2].map((i) => (
        <div
          key={i}
          style={{
            width: 14,
            height: 14,
            borderRadius: 14,
            background: "#8e8e93",
            opacity: 0.4 + 0.6 * Math.max(0, Math.sin((frame - i * 4) / 4)),
            translate: `0px ${-6 * Math.max(0, Math.sin((frame - i * 4) / 4))}px`,
          }}
        />
      ))}
    </div>
  );
};

const Bubble: React.FC<{
  m: ChatMessage;
  start: number;
  showAvatar: boolean;
  highlight: boolean;
}> = ({ m, start, showAvatar, highlight }) => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const s = spring({ frame: frame - start, fps, config: { damping: 13, mass: 0.6 } });
  const glow = highlight
    ? interpolate(frame, [start + 8, start + 22], [0, 1], { extrapolateLeft: "clamp", extrapolateRight: "clamp" })
    : 0;
  const mine = m.from === "me";
  return (
    <div
      style={{
        display: "flex",
        justifyContent: mine ? "flex-end" : "flex-start",
        alignItems: "flex-start",
        gap: 18,
        height: bubbleHeight(m),
        marginBottom: ROW_GAP,
        opacity: frame < start ? 0 : 1,
      }}
    >
      {!mine && (
        <div style={{ width: 76, flexShrink: 0 }}>
          {showAvatar && <BlurredAvatar size={76} />}
        </div>
      )}
      <div
        style={{
          maxWidth: 560,
          padding: "17px 28px",
          borderRadius: 38,
          fontFamily: inter,
          fontSize: FONT,
          lineHeight: `${LINE}px`,
          fontWeight: 500,
          color: mine ? "white" : "#1c1c1e",
          background: mine ? "linear-gradient(180deg, #6AA6FA, #4D8EF2)" : "#E9E9EB",
          transformOrigin: mine ? "100% 100%" : "0% 100%",
          scale: `${0.6 + 0.4 * s}`,
          translate: `0px ${(1 - s) * 30}px`,
          boxShadow: highlight
            ? `0 0 0 ${4 * glow}px ${HOT}, 0 0 ${60 * glow}px rgba(255,94,138,${0.8 * glow})`
            : "none",
        }}
      >
        {m.text}
      </div>
    </div>
  );
};

const Phone: React.FC<{ messages: ChatMessage[] }> = ({ messages }) => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const tl = timeline(messages);

  // Cumulative content bottom per message, used for auto-scroll
  const bottoms: number[] = [];
  messages.reduce((acc, m, i) => {
    bottoms[i] = acc + bubbleHeight(m) + ROW_GAP;
    return bottoms[i];
  }, 24);

  let scroll = 0;
  tl.forEach((t, i) => {
    const target = Math.max(0, bottoms[i] + 110 - VIEWPORT);
    const prev = i === 0 ? 0 : Math.max(0, bottoms[i - 1] + 110 - VIEWPORT);
    const s = spring({ frame: frame - t.start, fps, config: { damping: 200 } });
    if (frame >= t.start) scroll = prev + (target - prev) * s;
  });

  const typingIdx = tl.findIndex((t) => t.typingStart !== null && frame >= t.typingStart && frame < t.start);
  const entry = spring({ frame: frame - CHAT_START, fps, config: { damping: 18, mass: 1.1 } });
  const lastStart = tl[tl.length - 1].start;
  const zoom = interpolate(frame, [lastStart + 4, lastStart + 30], [0, 1], {
    extrapolateLeft: "clamp",
    extrapolateRight: "clamp",
    easing: Easing.bezier(0.16, 1, 0.3, 1),
  });

  return (
    <div
      style={{
        position: "absolute",
        left: 110,
        top: 330,
        width: 860,
        height: 1480,
        transform: `perspective(2400px) translateY(${(1 - entry) * 900}px) rotateX(${(1 - entry) * 25 + Math.sin(frame / 60) * 1.5}deg) rotateY(${Math.cos(frame / 75) * 2.5}deg) scale(${1 + zoom * 0.06})`,
        transformOrigin: "50% 80%",
      }}
    >
      {/* glow */}
      <div
        style={{
          position: "absolute",
          inset: -60,
          borderRadius: 120,
          background: `linear-gradient(135deg, ${ACCENT}, ${HOT})`,
          filter: "blur(70px)",
          opacity: 0.45 + zoom * 0.3,
        }}
      />
      <div
        style={{
          position: "absolute",
          inset: 0,
          borderRadius: 72,
          background: "#0d0d12",
          padding: 14,
          boxShadow: "0 40px 120px rgba(0,0,0,0.6), inset 0 0 0 2px rgba(255,255,255,0.12)",
        }}
      >
        <div style={{ position: "relative", width: "100%", height: "100%", borderRadius: 60, overflow: "hidden", background: "white" }}>
          {/* status bar */}
          <div style={{ height: 64, background: "#000", color: "white", fontFamily: inter, fontWeight: 600, fontSize: 26, display: "flex", alignItems: "center", justifyContent: "space-between", padding: "0 44px" }}>
            <span>3:37</span>
            <span>5G ▴ 69%</span>
          </div>
          {/* header */}
          <div style={{ height: 120, display: "flex", alignItems: "center", gap: 26, padding: "0 34px", borderBottom: "2px solid #e5e5ea", background: "white", position: "relative", zIndex: 2 }}>
            <span style={{ fontSize: 46, color: "#8e8e93", fontFamily: inter }}>←</span>
            <BlurredAvatar size={80} />
            <span style={{ fontFamily: inter, fontWeight: 700, fontSize: 40, color: "#1c1c1e", filter: "blur(11px)" }}>Xxxxxx</span>
            <span style={{ width: 34, height: 34, borderRadius: 34, background: "#3d7cf0", color: "white", fontSize: 22, display: "flex", alignItems: "center", justifyContent: "center", fontFamily: inter, fontWeight: 800 }}>✓</span>
            <div style={{ marginLeft: "auto", fontFamily: inter, fontSize: 22, fontWeight: 700, color: "#8e8e93", letterSpacing: 2, border: "2px solid #e5e5ea", padding: "8px 16px", borderRadius: 30 }}>
              FACE &amp; NAME BLURRED
            </div>
          </div>
          {/* messages */}
          <div style={{ position: "absolute", top: 184, left: 0, right: 0, height: VIEWPORT, overflow: "hidden", padding: "0 30px" }}>
            <div style={{ translate: `0px ${24 - scroll}px` }}>
              {messages.map((m, i) => (
                <Bubble
                  key={i}
                  m={m}
                  start={tl[i].start}
                  showAvatar={m.from === "her" && messages[i - 1]?.from !== "her"}
                  highlight={i === messages.length - 1}
                />
              ))}
              {typingIdx >= 0 && (
                <div style={{ position: "absolute", top: bottoms[typingIdx] - bubbleHeight(messages[typingIdx]) - ROW_GAP, left: 30 + 94 }}>
                  <TypingDots />
                </div>
              )}
            </div>
          </div>
          {/* composer */}
          <div style={{ position: "absolute", bottom: 0, left: 0, right: 0, height: 110, background: "white", display: "flex", alignItems: "center", gap: 20, padding: "0 30px", borderTop: "1px solid #eee" }}>
            <div style={{ width: 70, height: 70, borderRadius: 70, background: "#2f6fe0", color: "white", fontFamily: inter, fontWeight: 800, fontSize: 24, display: "flex", alignItems: "center", justifyContent: "center" }}>GIF</div>
            <div style={{ flex: 1, height: 70, borderRadius: 40, border: "2px solid #8e8e93", display: "flex", alignItems: "center", padding: "0 30px", fontFamily: inter, fontSize: 30, color: "#b0b0b5" }}>
              Type a message…
            </div>
          </div>
        </div>
      </div>
    </div>
  );
};

const NoteChip: React.FC<{ n: string; label: string; start: number; end: number }> = ({ n, label, start, end }) => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const s = spring({ frame: frame - start, fps, config: { damping: 15 } });
  const out = interpolate(frame, [end - 8, end], [1, 0], { extrapolateLeft: "clamp", extrapolateRight: "clamp" });
  if (frame < start || frame > end) return null;
  return (
    <div style={{ position: "absolute", top: 130, left: 0, right: 0, display: "flex", justifyContent: "center", opacity: s * out }}>
      <div
        style={{
          display: "flex",
          alignItems: "center",
          gap: 22,
          padding: "20px 40px 20px 22px",
          borderRadius: 80,
          background: "rgba(255,255,255,0.08)",
          border: "1.5px solid rgba(255,255,255,0.22)",
          backdropFilter: "blur(20px)",
          boxShadow: "0 20px 60px rgba(0,0,0,0.4)",
          translate: `0px ${(1 - s) * -40}px`,
          scale: `${0.85 + 0.15 * s}`,
          filter: `blur(${(1 - s) * 8}px)`,
        }}
      >
        <span style={{ fontFamily: inter, fontWeight: 800, fontSize: 30, color: "white", background: `linear-gradient(135deg, ${ACCENT}, ${HOT})`, borderRadius: 40, padding: "10px 20px" }}>
          {n}
        </span>
        <span style={{ fontFamily: inter, fontWeight: 700, fontSize: 50, color: "white", letterSpacing: -1 }}>{label}</span>
      </div>
    </div>
  );
};

// ---------------- Outro ----------------
const Outro: React.FC<{ count: number; title: string }> = ({ count, title }) => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const a = spring({ frame, fps, config: { damping: 14 } });
  const b = spring({ frame: frame - 12, fps, config: { damping: 14 } });
  const c = spring({ frame: frame - 45, fps, config: { damping: 16 } });
  const n = Math.round(interpolate(frame, [0, 24], [0, count], { extrapolateRight: "clamp", easing: Easing.out(Easing.cubic) }));
  return (
    <AbsoluteFill style={{ justifyContent: "center", alignItems: "center", background: "rgba(7,7,13,0.82)", backdropFilter: "blur(24px)", opacity: interpolate(frame, [0, 8], [0, 1], { extrapolateRight: "clamp" }) }}>
      <div style={{ fontFamily: inter, fontWeight: 800, fontSize: 320, lineHeight: 1, letterSpacing: -12, color: "white", scale: `${0.7 + 0.3 * a}`, opacity: a, background: `linear-gradient(180deg, #fff, ${ACCENT})`, WebkitBackgroundClip: "text", WebkitTextFillColor: "transparent" }}>
        {n}
      </div>
      <div style={{ fontFamily: inter, fontWeight: 700, fontSize: 64, color: "white", marginTop: 10, opacity: b, translate: `0px ${(1 - b) * 40}px` }}>
        messages.
      </div>
      <div style={{ fontFamily: serif, fontStyle: "italic", fontSize: 104, color: HOT, marginTop: 20, opacity: b, translate: `0px ${(1 - b) * 40}px`, textAlign: "center", lineHeight: 1.05 }}>
        She asked to hang.
      </div>
      <div style={{ marginTop: 110, opacity: c, translate: `0px ${(1 - c) * 40}px`, display: "flex", flexDirection: "column", alignItems: "center", gap: 26 }}>
        <div style={{ fontFamily: inter, fontWeight: 600, fontSize: 36, letterSpacing: 8, color: "rgba(255,255,255,0.6)", textTransform: "uppercase" }}>
          Learn the system
        </div>
        <div style={{ fontFamily: inter, fontWeight: 800, fontSize: 60, color: "#07070D", background: "white", borderRadius: 100, padding: "26px 60px", boxShadow: `0 0 80px ${ACCENT}` }}>
          {title} →
        </div>
      </div>
    </AbsoluteFill>
  );
};

// ---------------- Main ----------------
export const ChatVideo: React.FC<ChatVideoProps> = ({ title, messages }) => {
  const { durationInFrames } = useVideoConfig();
  const tl = timeline(messages);
  const outroStart = durationInFrames - OUTRO_LEN;

  return (
    <AbsoluteFill style={{ backgroundColor: "#07070D" }}>
      <Background />

      <Sequence name="Chat" from={CHAT_START - 10} layout="none">
        <Phone messages={messages} />
      </Sequence>

      {NOTES.filter((x) => x.at < messages.length).map((x, i, arr) => (
        <NoteChip
          key={x.n}
          n={x.n}
          label={x.label}
          start={tl[x.at].start + 2}
          end={i < arr.length - 1 ? tl[arr[i + 1].at].start - 2 : outroStart}
        />
      ))}

      <Sequence name="Intro" durationInFrames={INTRO}>
        <Intro title={title} />
      </Sequence>

      <Sequence name="Outro" from={outroStart}>
        <Outro count={messages.length} title={title} />
      </Sequence>

      {/* ---- Sound ---- */}
      <Audio name="Music" src={staticFile("music.wav")} volume={0.55} />
      <Audio name="Intro whoosh" src={staticFile("sfx/whoosh.wav")} from={4} volume={0.7} />
      <Audio name="Phone whoosh" src={staticFile("sfx/whoosh.wav")} from={CHAT_START - 10} volume={0.6} />
      {messages.map((m, i) => (
        <Audio
          key={i}
          name={`Message ${i + 1} sound`}
          src={staticFile(m.from === "me" ? "sfx/sent.wav" : "sfx/received.wav")}
          from={tl[i].start}
          volume={0.8}
        />
      ))}
      <Audio name="Final ding" src={staticFile("sfx/ding.wav")} from={tl[tl.length - 1].start + 6} volume={0.6} />
      <Audio name="Outro whoosh" src={staticFile("sfx/whoosh.wav")} from={outroStart - 4} volume={0.7} />
    </AbsoluteFill>
  );
};
