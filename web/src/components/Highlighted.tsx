import { Fragment } from "react";

import type { Segment } from "../api/types";

/**
 * Text with the matching parts marked. The API sends plain segments, never HTML, and React renders
 * each one as text: a file containing "<script>" shows those characters, it can't run anything.
 * Non-matching parts are bare text nodes (no wrapper), so spaces at their edges survive everywhere,
 * including in a link's accessible name.
 */
export function Highlighted({ segments }: { segments: Segment[] }) {
  return (
    <>
      {segments.map((segment, i) =>
        segment.match ? (
          <mark key={i} className="rounded-sm bg-amber-200 px-0.5 text-inherit">
            {segment.text}
          </mark>
        ) : (
          <Fragment key={i}>{segment.text}</Fragment>
        ),
      )}
    </>
  );
}
