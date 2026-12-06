cask "trawl" do
  arch arm: "arm64"

  version "1.3.0"
  sha256 "d2f39da0d45c497cb13b66480b8cb8ded88aaf5822748a41e39f2c03349aab29"

  url "https://github.com/Crane-AI-Labs/trawl/releases/download/v#{version}/Trawl-#{version}-#{arch}.dmg",
      verified: "github.com/Crane-AI-Labs/trawl/"
  name "Trawl"
  desc "Offline semantic search for your local files — nothing leaves your computer"
  homepage "https://trawlsearch.com/"

  livecheck do
    url :url
    strategy :github_latest
  end

  depends_on arch: :arm64
  depends_on macos: ">= :ventura"

  app "Trawl.app"

  zap trash: [
    "~/Library/Application Support/Trawl",
    "~/Library/LaunchAgents/ai.craneailabs.trawl.autostart.plist",
    "~/Library/Preferences/ai.craneailabs.trawl.plist",
  ]
end
