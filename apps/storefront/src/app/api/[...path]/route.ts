import { handleStorefrontBffRequest } from "../../../lib/tenant/bff-proxy";

export const dynamic = "force-dynamic";

interface RouteContext {
  params: Promise<{ path: string[] }>;
}

async function dispatch(request: Request, context: RouteContext): Promise<Response> {
  const { path } = await context.params;
  return handleStorefrontBffRequest(request, path);
}

export async function GET(request: Request, context: RouteContext): Promise<Response> {
  return dispatch(request, context);
}

export async function POST(request: Request, context: RouteContext): Promise<Response> {
  return dispatch(request, context);
}

export async function PUT(request: Request, context: RouteContext): Promise<Response> {
  return dispatch(request, context);
}

export async function PATCH(request: Request, context: RouteContext): Promise<Response> {
  return dispatch(request, context);
}

export async function DELETE(request: Request, context: RouteContext): Promise<Response> {
  return dispatch(request, context);
}

export async function OPTIONS(request: Request, context: RouteContext): Promise<Response> {
  return dispatch(request, context);
}
