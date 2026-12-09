package com.dslplatform.json;

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

public class DeserializeAsTest {

	@CompiledJson
	public static class HasInterface {
		public int x;
		public Iface i;
	}

	@CompiledJson(deserializeAs = IsIfaceDefault.class)
	public interface Iface {
		int y();
		void y(int y);
	}

	@CompiledJson
	public static class IsIfaceDefault implements Iface {
		private int y;

		public int y() {
			return y;
		}

		public void y(int y) {
			this.y = y;
		}

		public IsIfaceDefault(int y) {
			this.y = y;
		}
	}

	@CompiledJson(name = "custom-name")
	public static class IsIfaceCustom implements Iface {
		private int y;

		public int y() {
			return y;
		}

		public void y(int y) {
			this.y = y;
		}

		public IsIfaceCustom(int y) {
			this.y = y;
		}
	}

	@CompiledJson(deserializeAs = DualTarget.class)
	public interface DualIface {
		int y();
		void y(int y);
	}

	@CompiledJson(formats = {CompiledJson.Format.OBJECT, CompiledJson.Format.ARRAY})
	public static class DualTarget implements DualIface {
		private int y;

		public DualTarget(int y) {
			this.y = y;
		}

		public int y() {
			return y;
		}

		public void y(int y) {
			this.y = y;
		}
	}

	@CompiledJson
	public static class HasDual {
		public int x;
		public DualIface i;
	}

	private final DslJson<Object> dslJson = new DslJson<>();

	@Test
	public void roundtripDefault() throws IOException {
		HasInterface hi = new HasInterface();
		hi.x = 505;
		hi.i = new IsIfaceDefault(-123);
		ByteArrayOutputStream os = new ByteArrayOutputStream();
		dslJson.serialize(hi, os);
		Assert.assertEquals("{\"i\":{\"y\":-123},\"x\":505}", os.toString());
		HasInterface res = dslJson.deserialize(HasInterface.class, os.toByteArray(), os.size());
		Assert.assertEquals(hi.x, res.x);
		Assert.assertEquals(hi.i.y(), res.i.y());
		Assert.assertEquals(hi.i.getClass(), res.i.getClass());
	}

	@Test
	public void roundtripCustom() throws IOException {
		HasInterface hi = new HasInterface();
		hi.x = 505;
		hi.i = new IsIfaceCustom(-123);
		ByteArrayOutputStream os = new ByteArrayOutputStream();
		dslJson.serialize(hi, os);
		Assert.assertEquals("{\"i\":{\"y\":-123},\"x\":505}", os.toString());
		HasInterface res = dslJson.deserialize(HasInterface.class, os.toByteArray(), os.size());
		Assert.assertEquals(hi.x, res.x);
		Assert.assertEquals(hi.i.y(), res.i.y());
		Assert.assertNotEquals(hi.i.getClass(), res.i.getClass());
	}

	@Test
	public void roundtripDualTarget() throws IOException {
		HasDual hd = new HasDual();
		hd.x = 505;
		hd.i = new DualTarget(-123);
		ByteArrayOutputStream os = new ByteArrayOutputStream();
		dslJson.serialize(hd, os);
		// write-only mixin wiring: no $type even though the target supports both formats
		Assert.assertFalse(os.toString().contains("$type"));
		Assert.assertTrue(os.toString().contains("\"y\":-123"));
		HasDual res = dslJson.deserialize(HasDual.class, os.toByteArray(), os.size());
		Assert.assertEquals(hd.x, res.x);
		Assert.assertEquals(DualTarget.class, res.i.getClass());
		Assert.assertEquals(-123, res.i.y());
	}

	@Test
	public void dualTargetReadsBothForms() throws IOException {
		// the dual-format target aliases both forms of the trait reader
		String objectForm = "{\"x\":1,\"i\":{\"y\":9}}";
		HasDual res = dslJson.deserialize(HasDual.class, objectForm.getBytes("UTF-8"), objectForm.length());
		Assert.assertEquals(1, res.x);
		Assert.assertEquals(DualTarget.class, res.i.getClass());
		Assert.assertEquals(9, res.i.y());

		String arrayForm = "{\"x\":1,\"i\":[9]}";
		HasDual res2 = dslJson.deserialize(HasDual.class, arrayForm.getBytes("UTF-8"), arrayForm.length());
		Assert.assertEquals(DualTarget.class, res2.i.getClass());
		Assert.assertEquals(9, res2.i.y());
	}
}
