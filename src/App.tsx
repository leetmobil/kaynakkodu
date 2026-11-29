const TARGET_URL = "https://www.leethotel.biz/";

export default function App() {
  return (
    <main className="w-screen h-screen overflow-hidden bg-[#0B0F14]">
      <iframe
        src={TARGET_URL}
        title="Leet Hotel"
        className="w-full h-full border-0 block"
        allow="autoplay; fullscreen; clipboard-read; clipboard-write; gamepad"
        referrerPolicy="strict-origin-when-cross-origin"
      />
    </main>
  );
}
