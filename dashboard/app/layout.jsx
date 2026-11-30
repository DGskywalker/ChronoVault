import "./globals.css";
import Nav from "@/components/Nav";
import { load } from "@/lib/data";

export const metadata = {
  title: "ChronoVault dashboard",
  description: "Benchmarks, data-quality and correctness results for ChronoVault, rendered from real runs.",
};

export default function RootLayout({ children }) {
  const idx = load("index.json");
  return (
    <html lang="en">
      <body>
        <div className="shell">
          <Nav />
          {children}
          <footer>
            Every number on this site is read from JSON files produced by real runs of the code in the repository
            {idx ? <> (exported {idx.generated_at})</> : null}. Data is <span className="badge">SYNTHETIC</span> unless a page says otherwise.
          </footer>
        </div>
      </body>
    </html>
  );
}
