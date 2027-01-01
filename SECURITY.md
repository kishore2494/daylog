# Security

Daylog holds people's diaries. If you find a way to read, change or lose somebody's data, please do not open an issue for it.

Report it privately: tab **Security** ▸ **Report a vulnerability** on <https://github.com/kishore2494/daylog>. Say which version and edition, and how to make it happen. You get an answer there, and your name in the release notes if you want it.

The newest version is the one that gets fixes. What the app connects to, and when, is in the [README](README.md#where-your-data-is); what comes in from outside (a backup file, a CSV file) is cleaned by `tameIn` and `backupLink` in `web/app.js`, and the Content-Security-Policy in `web/index.html` lets no script run that is not part of the app.
