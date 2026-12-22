{{- define "nacos-skill-sync.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "nacos-skill-sync.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- $name := default .Chart.Name .Values.nameOverride -}}
{{- if contains $name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- define "nacos-skill-sync.namespace" -}}
{{- default .Release.Namespace .Values.namespace -}}
{{- end -}}

{{- define "nacos-skill-sync.labels" -}}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
app.kubernetes.io/name: {{ include "nacos-skill-sync.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{- define "nacos-skill-sync.selectorLabels" -}}
app.kubernetes.io/name: {{ include "nacos-skill-sync.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "nacos-skill-sync.validate" -}}
{{- $_ := include "nacos-skill-sync.decimalInt" (list "maxBatch" .Values.maxBatch) -}}
{{- $_ := include "nacos-skill-sync.decimalInt" (list "maxBatchBytes" .Values.maxBatchBytes) -}}
{{- $_ := include "nacos-skill-sync.decimalInt" (list "maxZipBytes" .Values.maxZipBytes) -}}
{{- if gt (int .Values.replicas) 1 -}}
{{- fail "replicas must be 1 (single writer: cursor has no CAS)" -}}
{{- end -}}
{{- if not .Values.control.url -}}
{{- fail "control.url is required" -}}
{{- end -}}
{{- if and .Values.proxy.baseUrl (not .Values.proxy.existingSecret) -}}
{{- if not .Values.proxy.username -}}
{{- fail "proxy.username is required when proxy.baseUrl is set and proxy.existingSecret is empty" -}}
{{- end -}}
{{- if not .Values.proxy.password -}}
{{- fail "proxy.password is required when proxy.baseUrl is set and proxy.existingSecret is empty" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- define "nacos-skill-sync.warnings" -}}
{{- $warnings := list -}}
{{- if and .Values.apply (not .Values.allowlist) -}}
{{- $warnings = append $warnings "apply=true with empty allowlist: syncer stays in dry-run" -}}
{{- end -}}
{{- if and .Values.proxy.baseUrl (or (contains "ingress" .Values.proxy.baseUrl) (not (contains ".svc.cluster.local" .Values.proxy.baseUrl))) -}}
{{- $warnings = append $warnings "proxy.baseUrl is not an in-cluster service address: GET body forwarding must be verified" -}}
{{- end -}}
{{- $proxySeconds := regexReplaceAll "[^0-9].*$" (.Values.proxy.timeout | toString) "" | atoi -}}
{{- if and $proxySeconds (le $proxySeconds 20) -}}
{{- $warnings = append $warnings "proxy.timeout must be greater than 20s: it only applies when the env fallback is used, the page config takes precedence" -}}
{{- end -}}
{{- if not .Values.proxy.baseUrl -}}
{{- $warnings = append $warnings "proxy.baseUrl is empty: the syncer idles until the page config (/admin/skill-sync) is saved" -}}
{{- end -}}
{{- $warnings = append $warnings "proxy.* is fallback only: it is ignored as soon as the page config (/admin/skill-sync) exists" -}}
{{- join "; " $warnings -}}
{{- end -}}

{{- define "nacos-skill-sync.metricsPort" -}}
{{- regexReplaceAll "^.*:" .Values.httpAddr "" -}}
{{- end -}}

{{- define "nacos-skill-sync.decimalInt" -}}
{{- $name := index . 0 -}}
{{- $raw := index . 1 -}}
{{- if or (kindIs "int" $raw) (kindIs "int32" $raw) (kindIs "int64" $raw) (kindIs "uint64" $raw) -}}
{{- printf "%d" (int64 $raw) -}}
{{- else if kindIs "float64" $raw -}}
{{- $int := int64 $raw -}}
{{- if ne (float64 $int) (float64 $raw) -}}
{{- fail (printf "%s must be an integer, got %v: pass a plain integer (for example maxBatchBytes=%d)" $name $raw 33554432) -}}
{{- end -}}
{{- printf "%d" $int -}}
{{- else if kindIs "string" $raw -}}
{{- if not (regexMatch "^[0-9]+$" $raw) -}}
{{- fail (printf "%s must be a plain decimal integer, got %q: exponent and fraction forms are rejected" $name $raw) -}}
{{- end -}}
{{- $raw -}}
{{- else -}}
{{- fail (printf "%s must be a plain decimal integer, got %v" $name $raw) -}}
{{- end -}}
{{- end -}}

{{- define "nacos-skill-sync.proxySecretName" -}}
{{- .Values.proxy.existingSecret | default (include "nacos-skill-sync.fullname" .) -}}
{{- end -}}

{{- define "nacos-skill-sync.controlSecretName" -}}
{{- .Values.control.existingSecret | default (include "nacos-skill-sync.fullname" .) -}}
{{- end -}}
