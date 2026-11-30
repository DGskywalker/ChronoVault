"use client";
import Link from "next/link";
import { usePathname } from "next/navigation";

const PAGES = [
  ["/", "Overview"],
  ["/benchmarks/", "End to end"],
  ["/jmh/", "Micro-benchmarks"],
  ["/quality/", "Data quality"],
  ["/bitemporal/", "Bitemporal"],
  ["/integrity/", "Correctness"],
  ["/methodology/", "Methodology"],
];

export default function Nav() {
  const p = usePathname() || "/";
  const norm = p.endsWith("/") ? p : p + "/";
  return (
    <header className="top">
      <Link href="/" className="brand">ChronoVault</Link>
      <nav>
        {PAGES.map(([href, label]) => (
          <Link key={href} href={href} className={norm === href ? "on" : ""}>{label}</Link>
        ))}
      </nav>
    </header>
  );
}
