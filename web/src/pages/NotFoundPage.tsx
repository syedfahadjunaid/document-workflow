import { Link } from "react-router";

export function NotFoundPage() {
  return (
    <div className="py-12 text-center">
      <h1 className="text-xl font-semibold">Page not found</h1>
      <p className="mt-2 text-slate-600">
        <Link to="/" className="text-indigo-700 hover:underline">Back to your documents</Link>
      </p>
    </div>
  );
}
