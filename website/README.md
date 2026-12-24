# Miracast Receiver website

A static site built with Astro, separate from the Android project. It came from upstream and its download links point to upstream's releases.

Local development: run `npm install`, then `npm run dev`.
Build: `npm run build`; the output is in `dist`.

After connecting the GitHub repository to Cloudflare Pages, set:
- Root directory: `website`
- Build command: `npm run build`
- Output directory: `dist`

Enable Preview deployments to get preview links for pull requests. Use the repository's main branch for publishing. The repository owner has to authorize Cloudflare's access to GitHub the first time.

The download button points to GitHub Releases instead of a fixed test build or old version. The page image comes from docs/images/tv-name-home.png in this repository.
