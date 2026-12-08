import { CalculateMetadataFunction, Composition } from "remotion";
import { ChatVideo, ChatVideoProps, chatDuration } from "./ChatVideo";
import { HerAsk } from "./HerAsk";
import { HerAsk10 } from "./HerAsk10";

const calculateMetadata: CalculateMetadataFunction<ChatVideoProps> = ({ props }) => {
  return { durationInFrames: chatDuration(props.messages) };
};

export const RemotionRoot: React.FC = () => {
  return (
    <>
      <Composition id="HerAsk10" component={HerAsk10} durationInFrames={300} fps={30} width={1080} height={1920} />
      <Composition id="HerAsk" component={HerAsk} durationInFrames={150} fps={30} width={1080} height={1920} />
      <Composition
        id="TextGameBreakdown"
        component={ChatVideo}
        durationInFrames={720}
        fps={30}
        width={1080}
        height={1920}
        calculateMetadata={calculateMetadata}
        defaultProps={{
          title: "F*ck Date Accelerator",
          messages: [
            { from: "her", text: "Hey" },
            { from: "me", text: "Hey ;)" },
            { from: "her", text: "Hru ?" },
            { from: "me", text: "Amazing! You?" },
            { from: "her", text: "That’s good lmao. I’m alright" },
            { from: "me", text: "Well, you're going to go from \"alright\" to feeling amazing with me" },
            { from: "her", text: "Oh really ?" },
            { from: "her", text: "Wow" },
            { from: "me", text: "Yes, I'm going to give you the most amazing experience of your life!" },
            { from: "her", text: "Oh wow I’m looking forward to it." },
            { from: "her", text: "Such as" },
            { from: "me", text: "It could be quite explicit, you sure you wanna know?" },
            { from: "her", text: "Ohhh ur talking sexual experience" },
            { from: "her", text: "I seee" },
            { from: "her", text: "When would u wanna hang ?" },
          ],
        }}
      />
    </>
  );
};
