fn main() {
    // The plugins live in this app (Kotlin: VoicePlugin.kt, BrainPlugin.kt, PilotPlugin.kt, CommandPlugin.kt): declare
    // their commands so the HUD may call them (capabilities/default.json).
    let plugin = |commands: &'static [&'static str]| {
        tauri_build::InlinedPlugin::new()
            .commands(commands)
            .default_permission(tauri_build::DefaultPermissionRule::AllowAllCommands)
    };
    tauri_build::try_build(
        tauri_build::Attributes::new()
            .plugin(
                "ultronvoice",
                plugin(&[
                    "listen",
                    "speak",
                    "stop",
                    "qr",
                    "start_wake",
                    "stop_wake",
                    "pause_wake",
                    "resume_wake",
                    "wake_status",
                    "set_wake_sensitivity",
                    "wake_calibration",
                    "battery_status",
                    "request_battery_optimization",
                    "route_local",
                    "request_exact_alarm",
                    "memory_prompt",
                    "conv_context",
                    "conv_record_turn",
                    "conv_clear",
                    "plan_media",
                    "launch_media",
                    "app_info",
                    "open_update_url",
                    "export_backup",
                    "import_backup",
                    "consume_locked_chat",
                ]),
            )
            .plugin(
                "ultronbrain",
                plugin(&[
                    "cloud",
                    "aistop",
                    "gemma",
                    "gemmawarm",
                    "gemmaget",
                    "gemmastatus",
                    "gemmadelete",
                    "open",
                    "paste",
                    "vaultget",
                    "vaultset",
                ]),
            )
            .plugin("ultronpilot", plugin(&["state", "allow", "fly", "halt"]))
            .plugin("ultroncommand", plugin(&["run", "lookup"])),
    )
    .expect("tauri build");
}
