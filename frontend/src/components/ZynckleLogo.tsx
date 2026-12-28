import { useId } from 'react';
import './zynckle-logo.css';

export type ZynckleLogoVariant = 'mark' | 'bare' | 'hero';

export interface ZynckleLogoProps {
  /** Rendered width/height in pixels. */
  size?: number;
  /**
   * - `mark`: Machined obsidian squircle plate with rotating rim sheen + kinetic Z & orbits (for headers, badges, cards).
   * - `bare`: Floating kinetic Z & orbits without a background plate (for compact colophons/footers).
   * - `hero`: Full 3D armillary chronometer showcase with 60-tick dial, 3 intersecting orbits & dual-filament Z.
   */
  variant?: ZynckleLogoVariant;
  /** For `hero` variant: adapt ink to current light/dark theme instead of fixed white-on-obsidian. */
  themed?: boolean;
  className?: string;
}

/* Exact mathematically centered split-Z arm geometry on a 64x64 grid (center 32,32).
   Top bar height: 5.4 | Diagonal width: 7.8 / sqrt(2) = 5.51 | Parallel 45° inner bevel facing center diamond. */
const Z_ARM_TOP = 'M20.4 18.5H45.2V22.7L38.15 29.75L34.25 25.85L36.2 23.9H18.8Z';
const Z_ARM_BOT = 'M43.6 45.5H18.8V41.3L25.85 34.25L29.75 38.15L27.8 40.1H45.2Z';
const Z_DIAMOND = 'M32 28.4L35.6 32L32 35.6L28.4 32Z';

/* Energy trace paths running along the centerline of each Z arm into the center diamond nexus. */
const Z_TRACE_TOP = 'M19.8 21.2H42.4L35.8 27.8';
const Z_TRACE_BOT = 'M44.2 42.8H21.6L28.2 36.2';

/* Mark elliptical orbit path (centered 32,32, rx=23.5, ry=9.2, pathLength=100). */
const MARK_ORBIT_PATH = 'M8.5 32A23.5 9.2 0 1 0 55.5 32A23.5 9.2 0 1 0 8.5 32Z';

/* Hero elliptical orbit paths (centered 120,120). */
const HERO_ORBIT_A = 'M24 120A96 34 0 1 0 216 120A96 34 0 1 0 24 120Z';
const HERO_ORBIT_B = 'M24 120A96 34 0 1 0 216 120A96 34 0 1 0 24 120Z';
const HERO_ORBIT_C = 'M18 120A102 18 0 1 0 222 120A102 18 0 1 0 18 120Z';

const HERO_TICKS = Array.from({ length: 60 }, (_, i) => ({
  angle: i * 6,
  major: i % 5 === 0,
  cardinal: i % 15 === 0,
}));

export function ZynckleLogo({ size = 32, variant = 'mark', themed = false, className = '' }: ZynckleLogoProps) {
  const uid = useId().replace(/[^a-zA-Z0-9_-]/g, '');

  if (variant === 'hero') {
    const orbitAId = `${uid}-ha`;
    const orbitBId = `${uid}-hb`;
    const orbitCId = `${uid}-hc`;
    const glowId = `${uid}-hg`;
    const sheenId = `${uid}-hs`;
    const plateGradId = `${uid}-hp`;
    const armClipId = `${uid}-hc-arm`;

    return (
      <span
        className={`zy-logo zy-logo-hero zy-logo-keep ${themed ? 'zy-logo-hero-themed' : ''} ${className}`.trim()}
        style={{ width: size, height: size }}
        aria-hidden="true"
      >
        <svg viewBox="0 0 240 240" width={size} height={size} fill="none" className="zy-logo-svg">
          <defs>
            <radialGradient id={plateGradId} cx="50%" cy="46%" r="54%">
              <stop offset="0%" stopColor="currentColor" stopOpacity="0.14" />
              <stop offset="55%" stopColor="currentColor" stopOpacity="0.04" />
              <stop offset="100%" stopColor="currentColor" stopOpacity="0" />
            </radialGradient>
            <filter id={glowId} x="-50%" y="-50%" width="200%" height="200%">
              <feGaussianBlur stdDeviation="2.6" result="blur" />
              <feMerge>
                <feMergeNode in="blur" />
                <feMergeNode in="SourceGraphic" />
              </feMerge>
            </filter>
            <linearGradient id={sheenId} x1="0%" y1="0%" x2="100%" y2="100%">
              <stop offset="0%" stopColor="currentColor" stopOpacity="0.78" />
              <stop offset="48%" stopColor="currentColor" stopOpacity="1" />
              <stop offset="100%" stopColor="currentColor" stopOpacity="0.72" />
            </linearGradient>
            <clipPath id={armClipId}>
              <path d={Z_ARM_TOP} />
              <path d={Z_ARM_BOT} />
            </clipPath>
          </defs>

          {/* Ambient monochrome radial depth */}
          <circle cx="120" cy="120" r="112" fill={`url(#${plateGradId})`} className="zy-logo-ambient" />

          {/* Outermost 60-tick precision chronometer dial */}
          <g className="zy-logo-dial-cw">
            <circle cx="120" cy="120" r="108" stroke="currentColor" strokeOpacity="0.18" strokeWidth="0.8" />
            {HERO_TICKS.map(tick => (
              <line
                key={tick.angle}
                x1="120"
                y1={tick.cardinal ? '8' : tick.major ? '10.5' : '12.5'}
                x2="120"
                y2="16.5"
                stroke="currentColor"
                strokeWidth={tick.cardinal ? '1.6' : tick.major ? '1.1' : '0.7'}
                strokeOpacity={tick.cardinal ? '0.85' : tick.major ? '0.45' : '0.2'}
                transform={`rotate(${tick.angle} 120 120)`}
              />
            ))}
          </g>

          {/* Coordinate hairlines */}
          <g className="zy-logo-axes" opacity="0.22">
            <line x1="120" y1="22" x2="120" y2="218" stroke="currentColor" strokeWidth="0.7" strokeDasharray="3 5" />
            <line x1="22" y1="120" x2="218" y2="120" stroke="currentColor" strokeWidth="0.7" strokeDasharray="3 5" />
          </g>

          {/* Counter-rotating segmented gyroscopic aperture */}
          <g className="zy-logo-gyro-ccw">
            <circle
              cx="120"
              cy="120"
              r="84"
              stroke="currentColor"
              strokeOpacity="0.32"
              strokeWidth="1.2"
              strokeDasharray="46 22 10 22"
              strokeLinecap="round"
            />
          </g>

          {/* Orbit Plane C: Equatorial deep gyroscope */}
          <g transform="rotate(-3 120 120)">
            <path id={orbitCId} d={HERO_ORBIT_C} stroke="currentColor" strokeOpacity="0.18" strokeWidth="1" />
            <path
              d={HERO_ORBIT_C}
              pathLength={100}
              stroke="currentColor"
              strokeOpacity="0.7"
              strokeWidth="1.6"
              strokeLinecap="round"
              strokeDasharray="11 89"
            >
              <animate attributeName="stroke-dashoffset" from="11" to="-89" dur="9.7s" repeatCount="indefinite" />
            </path>
            <circle r="2.6" fill="currentColor" filter={`url(#${glowId})`}>
              <animateMotion dur="9.7s" repeatCount="indefinite">
                <mpath href={`#${orbitCId}`} />
              </animateMotion>
            </circle>
          </g>

          {/* Orbit Plane A: Tilted -32° with luminous comet satellite */}
          <g transform="rotate(-32 120 120)">
            <path id={orbitAId} d={HERO_ORBIT_A} stroke="currentColor" strokeOpacity="0.26" strokeWidth="1.1" />
            <path
              d={HERO_ORBIT_A}
              pathLength={100}
              stroke="currentColor"
              strokeOpacity="0.95"
              strokeWidth="2.1"
              strokeLinecap="round"
              strokeDasharray="18 82"
            >
              <animate attributeName="stroke-dashoffset" from="18" to="-82" dur="5.3s" repeatCount="indefinite" />
            </path>
            <circle r="4.1" fill="currentColor" filter={`url(#${glowId})`}>
              <animateMotion dur="5.3s" repeatCount="indefinite">
                <mpath href={`#${orbitAId}`} />
              </animateMotion>
            </circle>
            {/* Secondary antipodal micro-node */}
            <circle r="2.2" fill="currentColor" opacity="0.7">
              <animateMotion dur="5.3s" begin="-2.65s" repeatCount="indefinite">
                <mpath href={`#${orbitAId}`} />
              </animateMotion>
            </circle>
          </g>

          {/* Orbit Plane B: Tilted +32° counter-traveling comet */}
          <g transform="rotate(32 120 120)">
            <path id={orbitBId} d={HERO_ORBIT_B} stroke="currentColor" strokeOpacity="0.22" strokeWidth="1.1" />
            <path
              d={HERO_ORBIT_B}
              pathLength={100}
              stroke="currentColor"
              strokeOpacity="0.82"
              strokeWidth="1.9"
              strokeLinecap="round"
              strokeDasharray="15 85"
            >
              <animate attributeName="stroke-dashoffset" from="0" to="100" dur="6.9s" repeatCount="indefinite" />
            </path>
            <circle r="3.4" fill="currentColor" filter={`url(#${glowId})`}>
              <animateMotion dur="6.9s" repeatCount="indefinite" keyPoints="1;0" keyTimes="0;1" calcMode="linear">
                <mpath href={`#${orbitBId}`} />
              </animateMotion>
            </circle>
          </g>

          {/* Expanding dual sonar sync ripples */}
          <circle cx="120" cy="120" r="10" stroke="currentColor" strokeWidth="1.2" className="zy-logo-hero-pulse" />
          <circle cx="120" cy="120" r="10" stroke="currentColor" strokeWidth="1" className="zy-logo-hero-pulse zy-logo-pulse-delay" />

          {/* Machined inner housing ring framing the Z */}
          <g className="zy-logo-inner-ring-cw">
            <circle cx="120" cy="120" r="56" stroke="currentColor" strokeOpacity="0.26" strokeWidth="1.1" strokeDasharray="24 14 4 14" />
          </g>
          <circle cx="120" cy="120" r="49" stroke="currentColor" strokeOpacity="0.14" strokeWidth="0.9" />

          {/* Core Sculpted Split-Z & Rotating Nexus Diamond */}
          <g transform="translate(120 120) scale(2.45) translate(-32 -32)">
            {/* Subtle glowing outer halo trace around arms */}
            <path
              d={Z_ARM_TOP}
              pathLength={100}
              stroke="currentColor"
              strokeWidth="0.85"
              strokeOpacity="0.7"
              strokeDasharray="22 78"
              fill="none"
            >
              <animate attributeName="stroke-dashoffset" from="100" to="0" dur="3.6s" repeatCount="indefinite" />
            </path>
            <path
              d={Z_ARM_BOT}
              pathLength={100}
              stroke="currentColor"
              strokeWidth="0.85"
              strokeOpacity="0.7"
              strokeDasharray="22 78"
              fill="none"
            >
              <animate attributeName="stroke-dashoffset" from="0" to="100" dur="3.6s" repeatCount="indefinite" />
            </path>

            {/* Primary sculpted metallic monochrome Z arms */}
            <g className="zy-logo-core-breathe">
              <path d={Z_ARM_TOP} fill={`url(#${sheenId})`} />
              <path d={Z_ARM_BOT} fill={`url(#${sheenId})`} />

              {/* Sweeping metallic light reflection clipped to the Z blades */}
              <g clipPath={`url(#${armClipId})`}>
                <rect x="-24" y="10" width="16" height="44" fill="currentColor" opacity="0.45" className="zy-logo-blade-glint" />
              </g>
            </g>

            {/* Rotating floating central sync diamond with 4-point inner star glint */}
            <g className="zy-logo-diamond-spin" filter={`url(#${glowId})`}>
              <path d={Z_DIAMOND} fill="currentColor" />
            </g>
            <circle cx="32" cy="32" r="1.2" fill="var(--zy-logo-cut, #09090b)" className="zy-logo-core-eye" />

            {/* Vertex anchor nodes */}
            <circle cx="19.6" cy="21.2" r="1.05" fill="currentColor" className="zy-logo-vertex zy-logo-v1" />
            <circle cx="44.4" cy="42.8" r="1.05" fill="currentColor" className="zy-logo-vertex zy-logo-v2" />
          </g>
        </svg>
      </span>
    );
  }

  const orbit1Id = `${uid}-o1`;
  const orbit2Id = `${uid}-o2`;
  const glowId = `${uid}-g`;
  const svgSize = variant === 'mark' ? Math.round(size * 0.92) : size;

  return (
    <span
      className={`zy-logo zy-logo-${variant} zy-logo-keep ${className}`.trim()}
      style={{ width: size, height: size }}
      aria-hidden="true"
    >
      <svg viewBox="0 0 64 64" width={svgSize} height={svgSize} fill="none" className="zy-logo-svg">
        <defs>
          <filter id={glowId} x="-60%" y="-60%" width="220%" height="220%">
            <feGaussianBlur stdDeviation="1.4" result="blur" />
            <feMerge>
              <feMergeNode in="blur" />
              <feMergeNode in="SourceGraphic" />
            </feMerge>
          </filter>
        </defs>

        {/* Outer counter-rotating calibration arcs */}
        <g className="zy-logo-ring-cw">
          <circle
            cx="32"
            cy="32"
            r="26.5"
            stroke="currentColor"
            strokeOpacity="0.42"
            strokeWidth="1.5"
            strokeDasharray="24 14 7 14"
            strokeLinecap="round"
          />
        </g>

        {/* Orbit Plane 1 (-30°): comet arc + locked satellite bead */}
        <g transform="rotate(-30 32 32)">
          <path id={orbit1Id} d={MARK_ORBIT_PATH} stroke="currentColor" strokeOpacity="0.28" strokeWidth="1.15" />
          <path
            d={MARK_ORBIT_PATH}
            pathLength={100}
            stroke="currentColor"
            strokeOpacity="0.95"
            strokeWidth="2.1"
            strokeLinecap="round"
            strokeDasharray="19 81"
          >
            <animate attributeName="stroke-dashoffset" from="19" to="-81" dur="4.3s" repeatCount="indefinite" />
          </path>
          <circle r="2.7" fill="currentColor" filter={`url(#${glowId})`}>
            <animateMotion dur="4.3s" repeatCount="indefinite">
              <mpath href={`#${orbit1Id}`} />
            </animateMotion>
          </circle>
        </g>

        {/* Orbit Plane 2 (+30°): counter-orbiting comet */}
        <g transform="rotate(30 32 32)">
          <path id={orbit2Id} d={MARK_ORBIT_PATH} stroke="currentColor" strokeOpacity="0.2" strokeWidth="1.05" />
          <path
            d={MARK_ORBIT_PATH}
            pathLength={100}
            stroke="currentColor"
            strokeOpacity="0.78"
            strokeWidth="1.75"
            strokeLinecap="round"
            strokeDasharray="15 85"
          >
            <animate attributeName="stroke-dashoffset" from="0" to="100" dur="5.7s" repeatCount="indefinite" />
          </path>
          <circle r="2.2" fill="currentColor" filter={`url(#${glowId})`}>
            <animateMotion dur="5.7s" repeatCount="indefinite" keyPoints="1;0" keyTimes="0;1" calcMode="linear">
              <mpath href={`#${orbit2Id}`} />
            </animateMotion>
          </circle>
        </g>

        {/* Center sync sonar ripple */}
        <circle cx="32" cy="32" r="4" stroke="currentColor" strokeWidth="1.4" className="zy-logo-pulse" />

        {/* Architectural split-Z silhouette */}
        <g className="zy-logo-core-breathe">
          <path d={Z_ARM_TOP} fill="currentColor" />
          <path d={Z_ARM_BOT} fill="currentColor" />
        </g>

        {/* Dual energy pulses racing inward along the Z arms into the diamond nexus */}
        <path
          d={Z_TRACE_TOP}
          pathLength={100}
          stroke="var(--zy-logo-cut, #09090b)"
          strokeWidth="1.5"
          strokeLinecap="round"
          strokeLinejoin="round"
          strokeDasharray="18 82"
          opacity="0.78"
        >
          <animate attributeName="stroke-dashoffset" from="18" to="-82" dur="2.6s" repeatCount="indefinite" />
        </path>
        <path
          d={Z_TRACE_BOT}
          pathLength={100}
          stroke="var(--zy-logo-cut, #09090b)"
          strokeWidth="1.5"
          strokeLinecap="round"
          strokeLinejoin="round"
          strokeDasharray="18 82"
          opacity="0.78"
        >
          <animate attributeName="stroke-dashoffset" from="18" to="-82" dur="2.6s" repeatCount="indefinite" />
        </path>

        {/* Central rotating diamond nexus */}
        <g className="zy-logo-diamond-spin" filter={`url(#${glowId})`}>
          <path d={Z_DIAMOND} fill="currentColor" />
        </g>
      </svg>
    </span>
  );
}

/** Paired animated editorial wordmark: crisp monochrome typography with a breathing sync dot. */
export function ZynckleWordmark({ className = '' }: { className?: string }) {
  return (
    <span className={`zy-wordmark zy-logo-keep ${className}`.trim()}>
      <span className="zy-wordmark-text">zynckle</span>
      <i className="zy-wordmark-dot" aria-hidden="true" />
    </span>
  );
}

export default ZynckleLogo;
