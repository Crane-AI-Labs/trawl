cask "trawl" do
  arch arm: "arm64"

  version "1.3.1"
  sha256 "e60431b8837e5f26659f0dcf1863bc840635c1cf4785e326c357a048642d17ed"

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
