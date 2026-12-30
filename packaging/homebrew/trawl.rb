cask "trawl" do
  arch arm: "arm64"

  version "1.4.0"
  sha256 "c8408c91aae4379fe29c6b0307598d07a892c29994724dc6272af6c0c99c6ff6"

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
