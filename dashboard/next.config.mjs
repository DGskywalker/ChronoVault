/** Static export: the dashboard is plain HTML + JSON, served by Vercel with no server code. */
const nextConfig = { output: "export", trailingSlash: true, images: { unoptimized: true } };
export default nextConfig;
