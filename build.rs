fn main() {
    if std::env::var_os("CARGO_CFG_WINDOWS").is_some() {
        let mut res = winresource::WindowsResource::new();
        res.set_icon("assets/icon.ico");
        res.set("ProductName", "Lainy Anime Tracker");
        res.set("FileDescription", "Lainy Anime Tracker");
        res.set("OriginalFilename", "Lainy Anime Tracker.exe");
        if let Err(err) = res.compile() {
            println!("cargo:warning=Failed to embed Windows icon: {err}");
        }
    }
}
