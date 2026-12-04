# CI/CD & Deployment Guide

Follow these steps to render, validate, and deploy the AI Gateway in CI/CD or production environments.

---

## 1. Create Required Data Collectors (Once per Organization)

Apigee requires the following **18 Data Collectors** to record granular token metrics (`prompt`, `uncached_prompt`, `cache_read`, `cache_write`, `thinking`, `completion`, `total`), per-token-type USD cost attribution (`uncached_prompt_cost`, `cache_read_cost`, `cache_write_cost`, `prompt_cost`, `completion_cost`, `total_cost`), and identity dimensions (`user_id`, `persona`, `team`):

```bash
TOKEN="$(gcloud auth print-access-token)"
for dc in \
  "dc_prompt_token_count:INTEGER" \
  "dc_uncached_prompt_token_count:INTEGER" \
  "dc_cache_read_token_count:INTEGER" \
  "dc_cache_write_token_count:INTEGER" \
  "dc_thinking_token_count:INTEGER" \
  "dc_completion_token_count:INTEGER" \
  "dc_total_token_count:INTEGER" \
  "dc_tx_uncached_prompt_cost_usd:FLOAT" \
  "dc_tx_cache_read_cost_usd:FLOAT" \
  "dc_tx_cache_write_cost_usd:FLOAT" \
  "dc_tx_prompt_cost_usd:FLOAT" \
  "dc_tx_completion_cost_usd:FLOAT" \
  "dc_tx_cost_usd:FLOAT" \
  "dc_model:STRING" \
  "dc_requested_model:STRING" \
  "dc_identity_user_id:STRING" \
  "dc_identity_persona:STRING" \
  "dc_identity_team:STRING"; do
  IFS=":" read -r name type <<< "$dc"
  apigeecli datacollectors create -o "$PROJECT_ID" -n "$name" -p "$type" -t "$TOKEN" || true
done
```

---

## 2. Dry-Run Template Validation (Pre-Deploy CI/CD)

Before packaging and deploying to Apigee, validate that your `values.yaml` configuration renders cleanly using `apigee-go-gen --dry-run xml` and preview any API Product / Persona changes with `scripts/sync-personas.sh --dry-run`:

```bash
# 1. Validate XML template rendering
apigee-go-gen render apiproxy \
    --template ./templates/ai-gateway/apiproxy.yaml \
    --values ./values.yaml \
    --dry-run xml

# 2. Preview API Product (llmOperationGroup) & Developer App upserts (zero network calls)
bash ./scripts/sync-personas.sh \
    --values ./values.yaml \
    --org "$PROJECT_ID" \
    --env "$APIGEE_ENV" \
    --dry-run
```

---

## 3. Sync Personas & Deploy Proxy Bundle

> [!IMPORTANT]
> **Service Account Prerequisite**: Because upstream **Gemini Enterprise Agent Platform** (formerly Vertex AI) targets and Google Cloud features (Model Armor, LLM Judge) authenticate using Google Cloud IAM tokens, attach a Service Account with `roles/aiplatform.user` (and `roles/modelarmor.user` if Model Armor is enabled) at deploy time using `-s "$SERVICE_ACCOUNT"`.

```bash
export SERVICE_ACCOUNT="ai-gateway-sa@${PROJECT_ID}.iam.gserviceaccount.com"

# 1. (Optional — Day 1 or when adding new personas/catalog models)
# Safely upsert Apigee API Products (llmOperationGroup) & Developer Apps
bash ./scripts/sync-personas.sh \
    --values ./values.yaml \
    --org "$PROJECT_ID" \
    --env "$APIGEE_ENV"

# 2. Render bundle from template
apigee-go-gen render apiproxy \
    --template ./templates/ai-gateway/apiproxy.yaml \
    --values ./values.yaml \
    --output ./out/ai-gateway.zip

# 3. Deploy to Apigee (uses your active `gcloud auth login` session; in headless Workload Identity CI without gcloud, pass `--default-token` instead of `-t`)
apigeecli apis create bundle \
    --name ai-gateway \
    --proxy-zip ./out/ai-gateway.zip \
    --org "$PROJECT_ID" \
    --env "$APIGEE_ENV" \
    -s "$SERVICE_ACCOUNT" \
    --ovr \
    --wait \
    -t "$(gcloud auth print-access-token)"
```

---

## 4. Verify the Deployment

Once deployed, verify your model catalog and inspect the `X-Gateway-*` response headers using `curl`:

```bash
# 1. Verify the dynamic model catalog
curl -s "https://$APIGEE_HOST/v1/models" \
  -H "x-api-key: $API_KEY" | jq .

# 2. Send a test request and inspect X-Gateway-* telemetry headers
curl -i -X POST "https://$APIGEE_HOST/v1/messages" \
  -H "x-api-key: $API_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "gemini-4-hydrogen",
    "max_tokens": 128,
    "messages": [{"role": "user", "content": "Hello!"}]
  }'
```

---

## 5. Launch the 6-Page Looker Studio Dashboard (1-Click)

Once the 18 Data Collectors are created and at least one test request has been processed, open the pre-built 6-page Looker Studio dashboard directly against your `$PROJECT_ID` (all 18 calculated fields, 6 USD currency formats, and filters are cloned automatically):

```bash
export TEMPLATE_REPORT_ID="b0d32234-837b-4453-9ede-a305eb1be679"
echo "Open in browser:"
echo "https://lookerstudio.google.com/reporting/create?c.mode=edit&c.reportId=${TEMPLATE_REPORT_ID}&r.reportName=Apigee+AI+Gateway+Analytics+%26+FinOps&ds.apigeeds.connector=apigee&ds.apigeeds.type=ANALYTICS&ds.apigeeds.orgId=${PROJECT_ID}"
```

See [Analytics & Looker Studio Dashboards](./looker-studio-dashboard.md#2-launch-the-pre-built-6-page-dashboard-in-1-click-recommended) for the interactive web launcher, IAM prerequisites (`roles/apigee.analyticsEditor`), and instructions for hosting a public copy for external teams.



