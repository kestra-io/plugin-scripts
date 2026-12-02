package io.kestra.plugin.scripts.powershell;

final class PowerShellDefaults {
    // dotnet/sdk ships pwsh on the PATH and is multi-arch; pinned to avoid surprise major upgrades.
    static final String DEFAULT_IMAGE = "mcr.microsoft.com/dotnet/sdk:10.0";

    private PowerShellDefaults() {
    }
}
