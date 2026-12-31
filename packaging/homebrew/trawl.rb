cask "trawl" do
  arch arm: "arm64"

  version "1.4.1"
  sha256 "e1453a061842a0fd3d0a22fc06fc48702860752ae7c792bf60bb2b172f24bd4c"

  url "https://github.com/Crane-AI-Labs/trawl/releases/download/v#{version}/Trawl-#{version}-#{arch}.dmg",
      verified: "github.com/Crane-AI-Labs/trawl/"
  name "Trawl"
  desc "Offline semantic search for your local files, nothing leaves your computer"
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
