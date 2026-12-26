/** @type {import('next').NextConfig} */
const nextConfig = {
  // Do not tell clients which framework serves the page.
  poweredByHeader: false,
  // Stop `next dev` from writing files with instructions for AI agents into the project.
  agentRules: false,
  experimental: {
    agentUpgrade: false,
  },
};

export default nextConfig;
