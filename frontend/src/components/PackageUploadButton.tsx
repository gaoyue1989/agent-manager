"use client";
import { useRef, useState } from "react";
import type { PackageRec } from "@/lib/api";

function parseWarningsJson(raw?: string): string {
  if (!raw) return "";
  const trimmed = raw.trim();
  if (!trimmed || trimmed === "null" || trimmed === "[]") return "";
  try {
    const parsed = JSON.parse(trimmed);
    if (Array.isArray(parsed)) {
      const items = parsed.filter((x): x is string => typeof x === "string" && x.trim().length > 0);
      return items.join("；");
    }
    return "";
  } catch {
    return trimmed;
  }
}

interface PackageUploadButtonProps {
  uploadFn: (file: File) => Promise<PackageRec>;
  onUploaded: (pkg: PackageRec, warning: string) => void | Promise<void>;
  onError?: (err: Error) => void;
  label?: string;
  className?: string;
  testId?: string;
}

export default function PackageUploadButton({
  uploadFn,
  onUploaded,
  onError,
  label = "上传新包",
  className = "bg-blue-600 hover:bg-blue-700 disabled:opacity-50 text-white text-sm rounded px-4 py-2",
  testId = "upload-pkg-btn",
}: PackageUploadButtonProps) {
  const inputRef = useRef<HTMLInputElement>(null);
  const [uploading, setUploading] = useState(false);

  const handleFile = async (file: File) => {
    setUploading(true);
    try {
      const rec = await uploadFn(file);
      const warning = parseWarningsJson(rec.warningsJson);
      await onUploaded(rec, warning);
    } catch (e: any) {
      onError?.(e instanceof Error ? e : new Error(String(e?.message || e)));
    } finally {
      setUploading(false);
      if (inputRef.current) inputRef.current.value = "";
    }
  };

  return (
    <>
      <input
        ref={inputRef}
        type="file"
        accept=".zip"
        className="hidden"
        data-testid={`${testId}-input`}
        onChange={(e) => {
          const file = e.target.files?.[0];
          if (file) handleFile(file);
        }}
      />
      <button
        type="button"
        disabled={uploading}
        data-testid={testId}
        onClick={() => inputRef.current?.click()}
        className={className}
      >
        {uploading ? "上传中…" : label}
      </button>
    </>
  );
}
