/** Static export: the dashboard is plain HTML + JSON, viewable from any static file server or straight from disk. */
const nextConfig = { output: "export", trailingSlash: true, images: { unoptimized: true } };
export default nextConfig;
